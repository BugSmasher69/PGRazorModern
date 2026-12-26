#pragma once

#include <stddef.h>
#include <stdint.h>

// Pure, device-independent Rare Candy target parsing and identity matching.
// The wire value is RC1|generation|latitude|longitude|FortId. FortId may be empty;
// in that case the caller must find exactly one stop at the requested coordinates.
#ifdef __cplusplus
extern "C" {
#endif

#define PGR_RARE_CANDY_FORT_ID_CAP 257
#define PGR_RARE_CANDY_COORD_TOLERANCE_METERS 5.0

struct PgrRareCandyTarget {
  uint64_t generation;
  double latitude;
  double longitude;
  char fort_id[PGR_RARE_CANDY_FORT_ID_CAP];
};

struct PgrRareCandyCandidate {
  const char *fort_id;  // null means an empty id
  double latitude;
  double longitude;
};

enum PgrRareCandyParseResult {
  PGR_RC_PARSE_OK = 0,
  PGR_RC_PARSE_INVALID = -1
};

enum PgrRareCandyMatchResult {
  PGR_RC_MATCH_OK = 0,
  PGR_RC_MATCH_MISSING = 1,
  PGR_RC_MATCH_AMBIGUOUS = 2,
  PGR_RC_MATCH_MISMATCH = 3,
  PGR_RC_MATCH_INVALID = 4
};

int pgr_rare_candy_parse_target(const char *text, size_t length,
                                PgrRareCandyTarget *out);
int pgr_rare_candy_match(const PgrRareCandyTarget *target,
                         const PgrRareCandyCandidate *candidates,
                         size_t candidate_count, size_t *matched_index);
double pgr_rare_candy_distance_meters(double lat1, double lon1,
                                      double lat2, double lon2);

#ifdef __cplusplus
}
#endif
