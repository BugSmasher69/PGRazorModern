#include "rare_candy_target.h"

#include <cassert>
#include <cmath>
#include <cstring>
#include <iostream>
#include <string>

static PgrRareCandyTarget target(const char *wire) {
  PgrRareCandyTarget out{};
  assert(pgr_rare_candy_parse_target(wire, std::strlen(wire), &out) == PGR_RC_PARSE_OK);
  return out;
}

static void invalid(const char *wire) {
  PgrRareCandyTarget out{};
  assert(pgr_rare_candy_parse_target(wire, std::strlen(wire), &out) == PGR_RC_PARSE_INVALID);
}

int main() {
  PgrRareCandyTarget by_id = target("RC1|42|40.722364000|-73.672348000|stop-abc");
  assert(by_id.generation == 42 && std::strcmp(by_id.fort_id, "stop-abc") == 0);
  PgrRareCandyTarget by_point = target("RC1|43|40.722364000|-73.672348000|");
  assert(by_point.fort_id[0] == '\0');
  invalid("RC1|0|40.0|-73.0|");
  invalid("RC1|01|40.0|-73.0|");
  invalid("RC1|42|40.0|-73.0");
  invalid("RC1|42|40.0|-73.0|a|b");
  invalid("RC1|42|nan|-73.0|");
  invalid("RC1|42|91.0|-73.0|");
  invalid("RC1|42|40.0|-181.0|");
  invalid("RC1|42|40.0|-73.0|bad\nid");

  const PgrRareCandyCandidate one[] = {{"stop-abc", 40.722364, -73.672348}};
  size_t at = 99;
  assert(pgr_rare_candy_match(&by_id, one, 1, &at) == PGR_RC_MATCH_OK && at == 0);
  const PgrRareCandyCandidate duplicate[] = {
      {"stop-abc", 40.722364, -73.672348},
      {"stop-abc", 40.722364, -73.672348}};
  assert(pgr_rare_candy_match(&by_id, duplicate, 2, &at) == PGR_RC_MATCH_AMBIGUOUS);
  const PgrRareCandyCandidate missing[] = {{"other", 40.722364, -73.672348}};
  assert(pgr_rare_candy_match(&by_id, missing, 1, &at) == PGR_RC_MATCH_MISSING);
  const PgrRareCandyCandidate wrong_point[] = {{"stop-abc", 41.0, -73.0}};
  assert(pgr_rare_candy_match(&by_id, wrong_point, 1, &at) == PGR_RC_MATCH_MISMATCH);

  assert(pgr_rare_candy_match(&by_point, one, 1, &at) == PGR_RC_MATCH_OK && at == 0);
  const PgrRareCandyCandidate empty_id[] = {{nullptr, 40.722364, -73.672348}};
  assert(pgr_rare_candy_match(&by_point, empty_id, 1, &at) == PGR_RC_MATCH_OK && at == 0);
  PgrRareCandyTarget no_generation = by_id;
  no_generation.generation = 0;
  assert(pgr_rare_candy_match(&no_generation, one, 1, &at) == PGR_RC_MATCH_INVALID);
  PgrRareCandyTarget unterminated = by_id;
  std::memset(unterminated.fort_id, 'x', sizeof(unterminated.fort_id));
  assert(pgr_rare_candy_match(&unterminated, one, 1, &at) == PGR_RC_MATCH_INVALID);
  const PgrRareCandyCandidate nearby[] = {
      {"one", 40.722364, -73.672348},
      {"two", 40.722365, -73.672348}};
  assert(pgr_rare_candy_match(&by_point, nearby, 2, &at) == PGR_RC_MATCH_AMBIGUOUS);
  const PgrRareCandyCandidate far[] = {{"one", 41.0, -73.0}};
  assert(pgr_rare_candy_match(&by_point, far, 1, &at) == PGR_RC_MATCH_MISSING);
  assert(pgr_rare_candy_distance_meters(40.0, -73.0, 40.0, -73.0) == 0.0);
  std::cout << "PASS Rare Candy target parsing and unique identity matching\n";
  return 0;
}
