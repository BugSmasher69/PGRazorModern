#include "rare_candy_target.h"

#include <cmath>
#include <cstring>

namespace {

bool valid_coordinate(double lat, double lon) {
  return std::isfinite(lat) && std::isfinite(lon) &&
         lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0;
}

bool decimal(const char *begin, const char *end, double &out) {
  if (begin == end) return false;
  const char *p = begin;
  bool negative = false;
  if (*p == '-') { negative = true; if (++p == end) return false; }
  // String.format(Locale.US, "%.9f") never emits an exponent, NaN or infinity.
  // Accept only that bounded decimal form, rather than strtod's locale/exponent rules.
  double value = 0.0;
  bool integer_digit = false;
  while (p != end && *p >= '0' && *p <= '9') {
    integer_digit = true;
    value = value * 10.0 + double(*p++ - '0');
  }
  if (!integer_digit) return false;
  if (p != end && *p == '.') {
    ++p;
    if (p == end) return false;
    double scale = 0.1;
    bool fraction_digit = false;
    while (p != end && *p >= '0' && *p <= '9') {
      fraction_digit = true;
      value += double(*p++ - '0') * scale;
      scale *= 0.1;
    }
    if (!fraction_digit) return false;
  }
  if (p != end || !std::isfinite(value)) return false;
  out = negative ? -value : value;
  return std::isfinite(out);
}

bool field(const char *&p, const char *end, const char *&begin, const char *&finish) {
  begin = p;
  while (p != end && *p != '|') ++p;
  finish = p;
  if (p != end) ++p;
  return true;
}

bool valid_fort_id(const char *begin, size_t length) {
  if (!begin || length >= PGR_RARE_CANDY_FORT_ID_CAP) return false;
  for (size_t i = 0; i < length; ++i) {
    unsigned char c = static_cast<unsigned char>(begin[i]);
    if (c == '|' || c == 0 || c < 0x20 || c == 0x7f) return false;
  }
  return true;
}

// Never call strlen on a fixed-size ABI field or an untrusted candidate until its bound has
// been checked. The wire parser always writes a terminator; this also protects direct C callers.
size_t bounded_id_length(const char *id) {
  if (!id) return 0;
  size_t length = 0;
  while (length < PGR_RARE_CANDY_FORT_ID_CAP && id[length] != '\0') ++length;
  return length;
}

}  // namespace

extern "C" int pgr_rare_candy_parse_target(const char *text, size_t length,
                                             PgrRareCandyTarget *out) {
  if (!text || !out || length == 0 || length > 1024) return PGR_RC_PARSE_INVALID;
  std::memset(out, 0, sizeof(*out));
  const char *p = text, *end = text + length;
  const char *a = nullptr, *b = nullptr;
  field(p, end, a, b);
  if (static_cast<size_t>(b - a) != 3 || std::memcmp(a, "RC1", 3) != 0 || b == end)
    return PGR_RC_PARSE_INVALID;

  field(p, end, a, b);
  if (a == b || b - a > 20 || b == end) return PGR_RC_PARSE_INVALID;
  uint64_t generation = 0;
  for (const char *q = a; q != b; ++q) {
    if (*q < '0' || *q > '9') return PGR_RC_PARSE_INVALID;
    unsigned digit = static_cast<unsigned>(*q - '0');
    if (generation > (UINT64_MAX - digit) / 10) return PGR_RC_PARSE_INVALID;
    generation = generation * 10 + digit;
  }
  if (generation == 0 || generation > static_cast<uint64_t>(INT64_MAX) ||
      (b - a > 1 && *a == '0')) return PGR_RC_PARSE_INVALID;
  out->generation = generation;

  field(p, end, a, b);
  if (b == end || !decimal(a, b, out->latitude)) return PGR_RC_PARSE_INVALID;
  field(p, end, a, b);
  if (b == end || !decimal(a, b, out->longitude)) return PGR_RC_PARSE_INVALID;
  if (!valid_coordinate(out->latitude, out->longitude)) return PGR_RC_PARSE_INVALID;

  // The FortId is the final field. A delimiter here would make the frame ambiguous.
  // p == end is valid only for the empty-id form, which has a trailing delimiter.
  const size_t id_length = static_cast<size_t>(end - p);
  if (!valid_fort_id(p, id_length)) return PGR_RC_PARSE_INVALID;
  if (id_length) std::memcpy(out->fort_id, p, id_length);
  out->fort_id[id_length] = '\0';
  return PGR_RC_PARSE_OK;
}

double pgr_rare_candy_distance_meters(double lat1, double lon1,
                                      double lat2, double lon2) {
  if (!valid_coordinate(lat1, lon1) || !valid_coordinate(lat2, lon2))
    return NAN;
  const double radians = 0.017453292519943295;
  const double dlat = (lat2 - lat1) * radians;
  const double dlon = (lon2 - lon1) * radians;
  const double a = std::sin(dlat / 2.0) * std::sin(dlat / 2.0) +
      std::cos(lat1 * radians) * std::cos(lat2 * radians) *
      std::sin(dlon / 2.0) * std::sin(dlon / 2.0);
  const double bounded = a < 0.0 ? 0.0 : (a > 1.0 ? 1.0 : a);
  return 12742000.0 * std::asin(std::sqrt(bounded));
}

extern "C" int pgr_rare_candy_match(const PgrRareCandyTarget *target,
                                      const PgrRareCandyCandidate *candidates,
                                      size_t candidate_count, size_t *matched_index) {
  if (!target || !matched_index || (candidate_count && !candidates) ||
      target->generation == 0 || target->generation > static_cast<uint64_t>(INT64_MAX) ||
      !valid_coordinate(target->latitude, target->longitude))
    return PGR_RC_MATCH_INVALID;
  const size_t target_id_length = bounded_id_length(target->fort_id);
  if (target_id_length >= PGR_RARE_CANDY_FORT_ID_CAP ||
      !valid_fort_id(target->fort_id, target_id_length)) return PGR_RC_MATCH_INVALID;
  *matched_index = 0;
  const bool by_id = target_id_length != 0;
  size_t matches = 0, matched = 0;
  bool id_coordinate_mismatch = false;
  for (size_t i = 0; i < candidate_count; ++i) {
    const PgrRareCandyCandidate &candidate = candidates[i];
    if (!valid_coordinate(candidate.latitude, candidate.longitude)) continue;
    const char *id = candidate.fort_id ? candidate.fort_id : "";
    const size_t id_length = bounded_id_length(id);
    if (id_length >= PGR_RARE_CANDY_FORT_ID_CAP || !valid_fort_id(id, id_length)) continue;
    if (by_id) {
      if (id_length != target_id_length || std::memcmp(id, target->fort_id, id_length) != 0) continue;
      ++matches;
      matched = i;
      if (pgr_rare_candy_distance_meters(target->latitude, target->longitude,
                                         candidate.latitude, candidate.longitude) >
          PGR_RARE_CANDY_COORD_TOLERANCE_METERS) id_coordinate_mismatch = true;
    } else {
      if (pgr_rare_candy_distance_meters(target->latitude, target->longitude,
                                         candidate.latitude, candidate.longitude) >
          PGR_RARE_CANDY_COORD_TOLERANCE_METERS) continue;
      ++matches;
      matched = i;
    }
  }
  if (matches == 0) return by_id && id_coordinate_mismatch ? PGR_RC_MATCH_MISMATCH : PGR_RC_MATCH_MISSING;
  if (matches != 1) return PGR_RC_MATCH_AMBIGUOUS;
  if (by_id && id_coordinate_mismatch) return PGR_RC_MATCH_MISMATCH;
  *matched_index = matched;
  return PGR_RC_MATCH_OK;
}
