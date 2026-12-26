#pragma once

#include "shared_metadata.h"
#include <stdint.h>

// Values are part of transport action 61 (rareCandyResult).
enum PgrRareCandyStatus {
  PGR_RC_WAITING = 0,
  PGR_RC_SPINNING = 1,
  PGR_RC_SPUN = 2,
  PGR_RC_SPIN_FAILED = 3,
  PGR_RC_REJECTED = 4,
  PGR_RC_TIMEOUT = 5,
  PGR_RC_TARGET_NOT_FOUND = 6,
  PGR_RC_ERROR = 7,
  PGR_RC_OFF = 8,
  PGR_RC_TARGET_AMBIGUOUS = 9,
  PGR_RC_TARGET_MISMATCH = 10
};

// Rare Candy's dedicated, spin-only native path. Both entry points are Unity owner-thread only.
// The target is read from transport string slot 32; boolean slot 42 is the whole-farm gate.
void pgr_rare_candy_tick(uint64_t tid, const PgrSharedMetadataOutput *metadata);
bool pgr_rare_candy_owns_session();
void pgr_rare_candy_stop(uint64_t tid);
