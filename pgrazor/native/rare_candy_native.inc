// Included by radius_spin.cpp after its anonymous runtime helpers. Keeping this state machine in the
// same translation unit lets it use the exact FortSearch RPC and result-polling bindings already
// validated by Area spin, without sharing VGP's singleton pending state.
#include "rare_candy.h"
#include "rare_candy_target.h"

namespace {

constexpr int64_t kRareResultTimeoutMs = 12000;
constexpr int64_t kRareRetryMs = 2500;
constexpr int64_t kRareTargetChangeGraceMs = 250;
constexpr double kRareSpinRangeMeters = 80.0;

struct RareSnapshot {
  bool fresh = false;
  bool running = false;
  bool vgp_enabled = false;
  bool active = false;
  bool map_visible = false;
  bool has_lat = false;
  bool has_lon = false;
  double lat = 0.0;
  double lon = 0.0;
  std::string target;
};

struct RareSpin {
  Root promise, reflection, rpc, stop;
  void *send = nullptr;
  int64_t sent = 0;
  int64_t wait_until = 0;
  uint64_t generation = 0;
  std::string wire;
  PgrRareCandyTarget target{};
  bool done = false;
  bool reported = false;
  int reported_status = -1;
  bool reported_success = false;
};

RareSpin rare;
bool rare_owner = false;

void rare_emit(uint64_t generation, bool success, int status) {
  const auto tr = transport();
  if (!tr || !tr->emit || generation > static_cast<uint64_t>(INT64_MAX)) return;
  const int64_t scalars[] = {static_cast<int64_t>(generation), success ? 1 : 0, status};
  tr->emit(61, scalars, 3, nullptr, 0);
}

void rare_status(uint64_t generation, bool success, int status) {
  // OFF is terminal for a generation. Once Java has revoked a target, a late result from its
  // request must not be reported as though it were still actionable.
  if (rare.reported && rare.generation == generation &&
      (rare.reported_status == PGR_RC_OFF ||
       (rare.reported_status == status && rare.reported_success == success))) return;
  rare.reported = true;
  rare.reported_status = status;
  rare.reported_success = success;
  rare_emit(generation, success, status);
}

void rare_clear_request() {
  rare.promise.reset();
  rare.reflection.reset();
  rare.rpc.reset();
  rare.stop.reset();
  rare.send = nullptr;
  rare.sent = 0;
}

void rare_forget_target(bool notify) {
  const uint64_t old_generation = rare.generation;
  const bool had_target = !rare.wire.empty() || rare.promise;
  const bool off_reported = rare.reported && rare.reported_status == PGR_RC_OFF &&
      rare.generation == old_generation;
  rare_clear_request();
  rare.wire.clear();
  rare.target = {};
  rare.generation = 0;
  rare.done = false;
  rare.wait_until = 0;
  rare.reported = false;
  rare.reported_status = -1;
  rare.reported_success = false;
  if (notify && had_target && old_generation && !off_reported) rare_emit(old_generation, false, PGR_RC_OFF);
}

bool rare_snapshot(RareSnapshot &out) {
  out = RareSnapshot{};
  const auto tr = transport();
  if (!tr || !tr->sample || !tr->get_bool || !tr->get_double || !tr->get_string) return false;
  PgrRuntimeTransportSample a{PGR_TRANSPORT_SAMPLE_VERSION, sizeof(a)};
  if (tr->sample(&a) != PGR_TRANSPORT_OK || !a.snapshot_fresh || a.fault ||
      a.snapshots_accepted == 0) return false;
  int running = 0, vgp_enabled = 0, active = 0, map_visible = 0;
  int has_lat = 0, has_lon = 0;
  double lat = 0.0, lon = 0.0;
  char raw[1024] = {};
  uint32_t raw_len = 0;
  if (tr->get_bool(42, &running) != PGR_TRANSPORT_OK ||
      tr->get_bool(37, &vgp_enabled) != PGR_TRANSPORT_OK ||
      tr->get_bool(3, &active) != PGR_TRANSPORT_OK ||
      tr->get_bool(38, &map_visible) != PGR_TRANSPORT_OK ||
      tr->get_double(0, &lat, &has_lat) != PGR_TRANSPORT_OK ||
      tr->get_double(1, &lon, &has_lon) != PGR_TRANSPORT_OK ||
      tr->get_string(32, raw, sizeof(raw), &raw_len) != PGR_TRANSPORT_OK ||
      raw_len >= sizeof(raw)) return false;
  PgrRuntimeTransportSample z{PGR_TRANSPORT_SAMPLE_VERSION, sizeof(z)};
  if (tr->sample(&z) != PGR_TRANSPORT_OK || !z.snapshot_fresh || z.fault ||
      z.snapshot_seq != a.snapshot_seq || z.generation != a.generation) return false;
  out.fresh = true;
  out.running = running == 1;
  out.vgp_enabled = vgp_enabled == 1;
  out.active = active == 1;
  out.map_visible = map_visible == 1;
  out.has_lat = has_lat == 1;
  out.has_lon = has_lon == 1;
  out.lat = lat;
  out.lon = lon;
  out.target.assign(raw, raw_len);
  return true;
}

bool rare_coordinates(const RareSnapshot &snapshot) {
  return snapshot.has_lat && snapshot.has_lon && std::isfinite(snapshot.lat) &&
      std::isfinite(snapshot.lon) && snapshot.lat >= -90.0 && snapshot.lat <= 90.0 &&
      snapshot.lon >= -180.0 && snapshot.lon <= 180.0;
}

bool rare_sendable(const RareSnapshot &snapshot, const std::string &wire) {
  return snapshot.fresh && snapshot.running && snapshot.target == wire &&
      !snapshot.vgp_enabled && snapshot.active && snapshot.map_visible && rare_coordinates(snapshot);
}

// FortSearchProto -> FortSearchOutProto through the same typed RPC handler used by Area spin.
void *rare_sender() {
  if (rare.send && rare.rpc) return rare.send;
  Root bag = service(cls("Niantic.Holoholo", "IItemBag"));
  require(bool(bag), "item bag unavailable");
  rare.rpc = Root(field<void *>(bag.get(), PGR_GAME_GYM_RUNTIME_CPP_ERHP_NAME,
                                "Niantic.Holoholo.Rpc.IRpcHandler"));
  require(bool(rare.rpc), "RPC unavailable");
  void *open = method(klass(rare.rpc.get()), "SendRpc", 5);
  require(fn<bool (*)(void *)>(boot.meta.method_is_generic)(open), "generic RPC");
  Root reflected(fn<void *(*)(void *, void *)>(exp("method_get_object"))(open, klass(rare.rpc.get())));
  Root types(fn<void *(*)(void *, uintptr_t)>(boot.runtime.array_new)(cls("System", "Type"), 2));
  void *ks[] = {cls("Holoholo.Rpc", "FortSearchProto"), cls("Holoholo.Rpc", "FortSearchOutProto")};
  for (int i = 0; i < 2; ++i) {
    Root t(type_object(ks[i]));
    void **slot = reinterpret_cast<void **>(static_cast<char *>(types.get()) + 32 + i * 8);
    fn<void (*)(void *, void **, void *)>(exp("gc_wbarrier_set_field"))(types.get(), slot, t.get());
  }
  void *args[] = {types.get()};
  rare.reflection = Root(call(reflected.get(), "MakeGenericMethod", 1, args));
  void *closed = fn<void *(*)(void *)>(exp("method_get_from_reflection"))(rare.reflection.get());
  require(closed && fn<bool (*)(void *)>(boot.meta.method_is_inflated)(closed), "closed RPC");
  return rare.send = closed;
}

// Unlike Area Spin, Rare Candy explicitly supports a coordinate-only target. Read the FortId
// without the Area Spin non-empty-ID requirement, but reject lossy/non-ASCII identities rather
// than accidentally matching a different stop after text conversion.
bool rare_fort_id(void *value, std::string &out) {
  out.clear();
  if (!value) return true;  // an empty FortId is the coordinate-only form
  const int n = fn<int(*)(void*)>(exp("string_length"))(value);
  if (n < 0 || n > 256) return false;
  const uint16_t *p = fn<const uint16_t*(*)(void*)>(boot.runtime.string_chars)(value);
  for (int i = 0; i < n; ++i) {
    const uint32_t c = p[i];
    // FortIds used by the game are ASCII. Refuse anything lossy; coordinate-only matching remains
    // available when the id is empty, and a malformed id can never authorize a spin.
    if (c == 0 || c < 0x20 || c == 0x7f || c >= 0x80) return false;
    out += static_cast<char>(c);
  }
  return true;
}

bool rare_fort_of(void *stop, Fort &out) {
  Root fort(call(stop, "get_FortData"));
  if (!fort) return false;
  if (!rare_fort_id(field<void*>(fort.get(), "FortId", "System.String"), out.id)) return false;
  out.lat = field<double>(fort.get(), "Latitude", "System.Double");
  out.lon = field<double>(fort.get(), "Longitude", "System.Double");
  return std::isfinite(out.lat) && std::isfinite(out.lon) &&
      out.lat >= -90.0 && out.lat <= 90.0 && out.lon >= -180.0 && out.lon <= 180.0;
}

void rare_discover(std::vector<void *> &stops, std::vector<Fort> &forts,
                   std::vector<PgrRareCandyCandidate> &candidates) {
  stops.clear();
  forts.clear();
  candidates.clear();
  static void *find = nullptr;
  if (!find) find = method(cls("UnityEngine", "Object"), "FindObjectsOfType", 1);
  void *args[] = {type_object(cls("Niantic.Holoholo.Pokestop", "MapPokestop"))};
  Root arr(invoke(find, nullptr, args));
  if (!arr) return;
  const size_t count = array_length(arr.get());
  stops.reserve(count < 800 ? count : 800);
  forts.reserve(count < 800 ? count : 800);
  for (size_t i = 0; i < count && i < 800; ++i) {
    void *stop = element(arr.get(), i);
    if (!stop || !alive(stop)) continue;
    Fort fort;
    try {
      if (!rare_fort_of(stop, fort)) continue;
    } catch (const Failure &) {
      continue;  // an unreadable stop is not evidence for a match
    }
    stops.push_back(stop);
    forts.push_back(std::move(fort));
  }
  // Build the C view only after the Fort vector is stable; c_str() pointers must not be invalidated.
  candidates.reserve(forts.size());
  for (const Fort &fort : forts)
    candidates.push_back({fort.id.c_str(), fort.lat, fort.lon});
}

void rare_poll(uint64_t tid, int64_t now) {
  const auto vr = static_cast<const PgrVgpResultsApi *>(pgrazor_vgp_results_api(1));
  require(vr && vr->poll, "results API");
  PgrVgpResultsResult out{};
  const int rc = vr->poll(rare.promise.get(), PGR_VR_PHASE_ENCOUNTER, tid, &out);
  if (rc == PGR_VR_PENDING) {
    if (now - rare.sent < kRareResultTimeoutMs) return;
    rare_clear_request();
    rare.done = true;
    rare_status(rare.generation, false, PGR_RC_TIMEOUT);
    return;
  }
  if (rc == PGR_VR_REJECTED) {
    rare_clear_request();
    rare.done = true;
    rare_status(rare.generation, false, PGR_RC_REJECTED);
    return;
  }
  if (rc != PGR_VR_DONE) {
    rare_clear_request();
    rare.done = true;
    rare_status(rare.generation, false, PGR_RC_ERROR);
    return;
  }
  Root response;
  response.h = out.value_handle;
  if (rare.reported && rare.reported_status == PGR_RC_OFF) {
    // The generation was revoked while this request was in flight. Consume the completed value and
    // release it without interpreting a possibly malformed response; no new target may race it.
    rare_clear_request();
    rare.done = true;
    return;
  }
  require(response && klass(response.get()) == cls("Holoholo.Rpc", "FortSearchOutProto"),
          "spin response identity");
  const std::string words = result_words(response.get());
  const bool success = words == "Success";
  rare_clear_request();
  rare.done = true;
  if (success) cooldown_record();
  rare_status(rare.generation, success, success ? PGR_RC_SPUN : PGR_RC_SPIN_FAILED);
}

// Keep discovery vectors alive for the duration of one send. These are only used on the owner thread.
std::vector<void *> rare_stops;
std::vector<Fort> rare_forts;
std::vector<PgrRareCandyCandidate> rare_candidates;

void rare_step(uint64_t tid) {
  const int64_t now = clock_ms();
  RareSnapshot snapshot;
  if (!rare_snapshot(snapshot)) {
    // A transient stale frame is not proof that Java revoked the target. Keep an in-flight request
    // rooted and polled; discarding it here could send a duplicate when a fresh frame returns.
    return;
  }
  // Revocation is not cancellation of an RPC already sent to the game. Publish OFF immediately,
  // but keep the old promise rooted and drain it before adopting a replacement target or releasing
  // ownership. Otherwise a removed/old stop could finish alongside a new FortSearch.
  if (rare.promise && (!snapshot.running || snapshot.target.empty() || snapshot.target != rare.wire)) {
    rare_owner = true;
    const bool off_reported = rare.reported && rare.reported_status == PGR_RC_OFF;
    if (!off_reported) {
      rare_status(rare.generation, false, PGR_RC_OFF);
      return;  // drain on later frames; never consume a result in the revocation frame itself
    }
    rare_poll(tid, now);
    if (rare.promise) return;
    rare_forget_target(false);  // OFF was already published for this generation.
    return;  // adopt the current snapshot target on the next owner-thread frame
  }
  rare_owner = snapshot.running;
  if (!snapshot.running) {
    if (!rare.wire.empty() || rare.promise) rare_forget_target(true);
    return;
  }
  if (snapshot.target.empty()) {
    if (!rare.wire.empty() || rare.promise) rare_forget_target(true);
    return;
  }

  if (snapshot.target != rare.wire) {
    if (!rare.wire.empty() || rare.promise) rare_forget_target(true);
    rare.wire = snapshot.target;
    rare.done = false;
    rare.reported = false;
    rare.reported_status = -1;
    rare.wait_until = now + kRareTargetChangeGraceMs;
    if (pgr_rare_candy_parse_target(rare.wire.data(), rare.wire.size(), &rare.target) != PGR_RC_PARSE_OK) {
      rare.generation = 0;
      rare.done = true;  // malformed input stays inert until a new target arrives
      rare_status(0, false, PGR_RC_ERROR);
      return;
    }
    rare.generation = rare.target.generation;
    return;  // the next frame may send only after the revocation/target transition is visible
  }
  if (rare.done || now < rare.wait_until) return;

  if (rare.promise) {
    // A result already sent may finish even if the map is temporarily not visible. A new target or
    // a stopped farm takes the revocation/drain branch above before this path can issue another RPC.
    rare_poll(tid, now);
    return;
  }
  // Area spin is ticked later in the encounter frame. Do not issue a second FortSearch while its
  // tap queue or in-flight request is still owned; its rare-permission branch drains that request
  // first. Waiting here is safer than racing two RPC producers or dropping the earlier result.
  if (radius_spin_busy()) {
    rare.wait_until = now + 250;
    return;
  }
  if (!rare_sendable(snapshot, rare.wire)) {
    // Never use a stale location or leave VGP running alongside the farm. The Java controller gets
    // an error and stops instead of waiting forever with an armed target.
    rare_status(rare.generation, false, PGR_RC_ERROR);
    rare.wait_until = now + kRareRetryMs;
    return;
  }

  rare_discover(rare_stops, rare_forts, rare_candidates);
  size_t matched = 0;
  const int match = pgr_rare_candy_match(&rare.target, rare_candidates.data(),
                                         rare_candidates.size(), &matched);
  if (match != PGR_RC_MATCH_OK) {
    const int status = match == PGR_RC_MATCH_AMBIGUOUS ? PGR_RC_TARGET_AMBIGUOUS
        : match == PGR_RC_MATCH_MISMATCH ? PGR_RC_TARGET_MISMATCH : PGR_RC_TARGET_NOT_FOUND;
    rare_status(rare.generation, false, status);
    rare.wait_until = now + kRareRetryMs;
    return;
  }
  if (matched >= rare_stops.size() || matched >= rare_forts.size()) {
    rare_status(rare.generation, false, PGR_RC_ERROR);
    rare.wait_until = now + kRareRetryMs;
    return;
  }
  void *stop = rare_stops[matched];
  const Fort fort = rare_forts[matched];
  // Root the selected Unity object before any further managed call can trigger a collection.
  rare.stop = Root(stop);
  const double distance = meters(snapshot.lat, snapshot.lon, fort.lat, fort.lon);
  if (!std::isfinite(distance) || distance > kRareSpinRangeMeters) {
    rare_status(rare.generation, false, PGR_RC_WAITING);
    rare.wait_until = now + 500;
    return;
  }
  if (!alive(stop) || place_flag(stop, pgr_shared_meta::H_VGP_M_COOLING, true)) {
    rare_status(rare.generation, false, PGR_RC_WAITING);
    rare.wait_until = now + kRareRetryMs;
    return;
  }

  // Fail closed if the snapshot changed while discovering/matching the stop. In particular, do not
  // send after VGP has been re-enabled or after Java has revoked/replaced the target generation.
  RareSnapshot verify;
  if (!rare_snapshot(verify) || !rare_sendable(verify, rare.wire)) {
    rare.wait_until = now + 250;
    return;
  }

  // The scene can change during the first discovery. Match it again, root the new stop, and use
  // that exact FortId/coordinate pair for the request instead of a stale raw pointer.
  rare_discover(rare_stops, rare_forts, rare_candidates);
  size_t finalMatched = 0;
  const int finalMatch = pgr_rare_candy_match(&rare.target, rare_candidates.data(),
                                               rare_candidates.size(), &finalMatched);
  if (finalMatch != PGR_RC_MATCH_OK) {
    const int status = finalMatch == PGR_RC_MATCH_AMBIGUOUS ? PGR_RC_TARGET_AMBIGUOUS
        : finalMatch == PGR_RC_MATCH_MISMATCH ? PGR_RC_TARGET_MISMATCH : PGR_RC_TARGET_NOT_FOUND;
    rare_status(rare.generation, false, status);
    rare.wait_until = now + kRareRetryMs;
    return;
  }
  if (finalMatched >= rare_stops.size() || finalMatched >= rare_forts.size()) {
    rare_status(rare.generation, false, PGR_RC_ERROR);
    rare.wait_until = now + kRareRetryMs;
    return;
  }
  void *finalStop = rare_stops[finalMatched];
  const Fort finalFort = rare_forts[finalMatched];
  rare.stop = Root(finalStop);
  const double finalDistance = meters(verify.lat, verify.lon, finalFort.lat, finalFort.lon);
  if (!std::isfinite(finalDistance) || finalDistance > kRareSpinRangeMeters) {
    rare_status(rare.generation, false, PGR_RC_WAITING);
    rare.wait_until = now + 500;
    return;
  }
  if (!alive(finalStop) || place_flag(finalStop, pgr_shared_meta::H_VGP_M_COOLING, true)) {
    rare_status(rare.generation, false, PGR_RC_WAITING);
    rare.wait_until = now + kRareRetryMs;
    return;
  }

  void *send = rare_sender();
  Root req(fn<void *(*)(void *)>(boot.runtime.object_new)(cls("Holoholo.Rpc", "FortSearchProto")));
  require(bool(req), "request allocation");
  call(req.get(), ".ctor");
  Root id(fn<void *(*)(const char *)>(boot.runtime.string_new)(finalFort.id.c_str()));
  putref(req.get(), "Id", "System.String", id.get());
  put(req.get(), "FortLatDegrees", "System.Double", finalFort.lat);
  put(req.get(), "FortLngDegrees", "System.Double", finalFort.lon);
  int mid = literal(cls("Holoholo.Rpc", "Method"), "FortSearch"), zero = 0, timeout = 10000;

  // Take the last snapshot after request setup and immediately before FortSearch. Recheck both
  // ownership and range with this snapshot; never send with stale or non-finite coordinates.
  RareSnapshot sendSnapshot;
  if (!rare_snapshot(sendSnapshot) || !rare_sendable(sendSnapshot, rare.wire)) {
    rare.wait_until = clock_ms() + 250;
    return;
  }
  const double sendDistance = meters(sendSnapshot.lat, sendSnapshot.lon, finalFort.lat, finalFort.lon);
  if (!std::isfinite(sendDistance) || sendDistance > kRareSpinRangeMeters) {
    rare_status(rare.generation, false, PGR_RC_WAITING);
    rare.wait_until = clock_ms() + 500;
    return;
  }
  put(req.get(), "PlayerLatDegrees", "System.Double", sendSnapshot.lat);
  put(req.get(), "PlayerLngDegrees", "System.Double", sendSnapshot.lon);
  void *args[] = {&mid, req.get(), &zero, &timeout, &zero};
  rare.promise = Root(invoke(send, rare.rpc.get(), args));
  require(bool(rare.promise), "spin outcome unknown");
  rare.sent = clock_ms();
  rare_status(rare.generation, false, PGR_RC_SPINNING);
}

}  // namespace

bool pgr_rare_candy_owns_session() { return rare_owner; }

void pgr_rare_candy_tick(uint64_t tid, const PgrSharedMetadataOutput *metadata) {
  if (busy || !tid || tid != uint64_t(gettid())) return;
  if (owner && owner != tid) return;
  struct Guard { Guard() { busy = true; } ~Guard() { busy = false; } } guard;
  owner = tid;
  md = metadata;
  try {
    if (!ready) {
      const auto api = static_cast<const PgrBootApi *>(pgrazor_runtime_bootstrap_api(1));
      boot.version = 1;
      boot.size = sizeof(boot);
      if (!api || api->snapshot(&boot) != 0) return;
      ready = true;
    }
    rare_step(tid);
  } catch (const Failure &failure) {
    rare_clear_request();
    rare.done = true;
    rare_status(rare.generation, false, PGR_RC_ERROR);
    event(std::string("rare-candy: ") + failure.where);
  } catch (...) {
    rare_clear_request();
    rare.done = true;
    rare_status(rare.generation, false, PGR_RC_ERROR);
    event("rare-candy: native failure");
  }
}

void pgr_rare_candy_stop(uint64_t tid) {
  if (owner != tid || busy) return;
  rare_owner = false;
  rare_forget_target(false);
}
