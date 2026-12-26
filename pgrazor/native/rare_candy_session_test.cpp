// Standalone behavioral fixture for the Rare Candy / Area spin ownership handoff.
// This includes the real translation unit so the fixture can drive its owner-thread state machines
// without a game or an IL2CPP runtime. Transport, GC handles and result polling are narrow fakes;
// no FortSearch request is allowed to escape into the fake managed world.
#include "radius_spin.cpp"

#include <cassert>
#include <cstring>
#include <iostream>
#include <string>
#include <unordered_map>
#include <vector>

namespace {

struct FakeEvent {
  uint32_t opcode = 0;
  std::vector<int64_t> scalars;
  std::vector<std::string> strings;
};

std::unordered_map<uintptr_t, void *> roots;
uintptr_t next_root = 1;
std::vector<FakeEvent> events;
int poll_calls = 0;
int poll_rc = PGR_VR_PENDING;

bool fresh = true;
bool fault = false;
bool changing_seq = false;
uint64_t sequence = 1;
uint64_t generation = 1;
int bools[PGR_TRANSPORT_BOOLS] = {};
double coordinates[2] = {40.0, -73.0};
int coordinate_present[2] = {1, 1};
std::string strings[PGR_TRANSPORT_STRINGS];

uintptr_t fake_root_new(void *object, int) {
  assert(object);
  const uintptr_t handle = next_root++;
  roots[handle] = object;
  return handle;
}
void *fake_root_target(uintptr_t handle) {
  auto found = roots.find(handle);
  return found == roots.end() ? nullptr : found->second;
}
void fake_root_free(uintptr_t handle) {
  assert(roots.erase(handle) == 1);
}

int fake_sample(PgrRuntimeTransportSample *out) {
  *out = {};
  out->version = PGR_TRANSPORT_SAMPLE_VERSION;
  out->size = sizeof(*out);
  out->snapshots_accepted = 1;
  out->snapshot_fresh = fresh ? 1 : 0;
  out->fault = fault ? 1 : 0;
  out->snapshot_seq = sequence + (changing_seq ? 1 : 0);
  out->generation = generation;
  return PGR_TRANSPORT_OK;
}

int fake_get_bool(uint32_t slot, int *out) {
  assert(slot < PGR_TRANSPORT_BOOLS && out);
  *out = bools[slot];
  return PGR_TRANSPORT_OK;
}

int fake_get_double(uint32_t slot, double *out, int *present) {
  assert(slot < 2 && out && present);
  *out = coordinates[slot];
  *present = coordinate_present[slot];
  return PGR_TRANSPORT_OK;
}

int fake_get_string(uint32_t slot, char *buffer, uint32_t capacity, uint32_t *length) {
  assert(slot < PGR_TRANSPORT_STRINGS && buffer && length);
  const std::string &value = strings[slot];
  *length = static_cast<uint32_t>(value.size());
  if (capacity < value.size()) return PGR_TRANSPORT_ERR_RANGE;
  if (!value.empty()) std::memcpy(buffer, value.data(), value.size());
  return PGR_TRANSPORT_OK;
}

int fake_emit(uint32_t opcode, const int64_t *scalars, uint32_t scalar_count,
              const PgrRuntimeTransportString *string_values, uint32_t string_count) {
  FakeEvent event;
  event.opcode = opcode;
  if (scalar_count) event.scalars.assign(scalars, scalars + scalar_count);
  for (uint32_t i = 0; i < string_count; ++i)
    event.strings.emplace_back(string_values[i].ptr, string_values[i].len);
  events.push_back(std::move(event));
  return PGR_TRANSPORT_OK;
}

int fake_poll(void *, uint32_t, uint64_t, PgrVgpResultsResult *out) {
  ++poll_calls;
  *out = {};
  out->version = PGR_VR_RESULT_VERSION;
  out->size = sizeof(*out);
  return poll_rc;
}

int fake_bootstrap(PgrBootBinding *out) {
  *out = {};
  out->version = PGR_BOOT_BINDING_VERSION;
  out->size = sizeof(*out);
  out->runtime.gchandle_new = reinterpret_cast<void *>(&fake_root_new);
  out->runtime.gchandle_get_target = reinterpret_cast<void *>(&fake_root_target);
  out->runtime.gchandle_free = reinterpret_cast<void *>(&fake_root_free);
  return 0;
}

int fake_resolve_class(const PgrMetaClassQuery *, PgrMetaClassResult *) {
  return -1;  // Any accidental managed discovery fails the fixture rather than going unnoticed.
}

PgrRuntimeTransportApi transport_api{};
PgrBootApi boot_api{};
PgrMetaApi meta_api{};
PgrVgpResultsApi results_api{};

void reset_fixture() {
  // Release roots through the same fake binding used by the production Root type.
  batch = Batch{};
  taps.clear();
  rare_clear_request();
  rare.wire.clear();
  rare.target = {};
  rare.generation = 0;
  rare.done = false;
  rare.wait_until = 0;
  rare.reported = false;
  rare.reported_status = -1;
  rare.reported_success = false;
  rare_owner = false;
  rare_stops.clear();
  rare_forts.clear();
  rare_candidates.clear();

  owner = 0;
  ready = true;  // The fixture supplies the small root binding below; no bootstrap is needed.
  busy = false;
  md = nullptr;
  spin_on = false;
  show_rewards = false;
  boot = PgrBootBinding{};
  boot.runtime.gchandle_new = reinterpret_cast<void *>(&fake_root_new);
  boot.runtime.gchandle_get_target = reinterpret_cast<void *>(&fake_root_target);
  boot.runtime.gchandle_free = reinterpret_cast<void *>(&fake_root_free);

  fresh = true;
  fault = false;
  changing_seq = false;
  sequence = 1;
  generation = 1;
  std::memset(bools, 0, sizeof(bools));
  coordinates[0] = 40.0;
  coordinates[1] = -73.0;
  coordinate_present[0] = coordinate_present[1] = 1;
  for (auto &value : strings) value.clear();
  strings[15] = "C9|0|0|75|0|0|0|0|0|1";
  bools[3] = bools[16] = bools[38] = 1;  // active, map, map-visible
  events.clear();
  poll_calls = 0;
  poll_rc = PGR_VR_PENDING;
  assert(roots.empty());
}

void prime_rare(const char *wire, uint64_t wanted_generation, void *promise = nullptr) {
  rare.wire = wire;
  assert(pgr_rare_candy_parse_target(rare.wire.data(), rare.wire.size(), &rare.target) == PGR_RC_PARSE_OK);
  rare.generation = wanted_generation;
  rare.done = false;
  rare.wait_until = 0;
  rare.reported = false;
  rare.reported_status = -1;
  if (promise) rare.promise = Root(promise);
}

bool has_action(uint32_t opcode) {
  for (const auto &event : events) if (event.opcode == opcode) return true;
  return false;
}

}  // namespace

extern "C" const void *pgrazor_runtime_transport_api(uint32_t version) {
  return version == 1 ? &transport_api : nullptr;
}
extern "C" const void *pgrazor_runtime_bootstrap_api(uint32_t version) {
  return version == 1 ? &boot_api : nullptr;
}
extern "C" const void *pgrazor_runtime_metadata_api(uint32_t version) {
  return version == 1 ? &meta_api : nullptr;
}
extern "C" const void *pgrazor_vgp_results_api(uint32_t version) {
  return version == 1 ? &results_api : nullptr;
}

int main() {
  transport_api.sample = &fake_sample;
  transport_api.get_bool = &fake_get_bool;
  transport_api.get_double = &fake_get_double;
  transport_api.get_string = &fake_get_string;
  transport_api.emit = &fake_emit;
  boot_api.snapshot = &fake_bootstrap;
  meta_api.resolve_class = &fake_resolve_class;
  results_api.poll = &fake_poll;

  const uint64_t tid = static_cast<uint64_t>(gettid());
  PgrSharedMetadataOutput metadata{};
  const char *wire = "RC1|7|40.000000000|-73.000000000|stop-abc";

  // 1. Rare Candy takes the map immediately: queued taps and an unsent Area spin batch are
  // revoked, and the Area spin hook is no longer installed.
  reset_fixture();
  bools[42] = 1;
  spin_on = true;
  batch.active = true;
  taps.emplace_back();
  pgr_radius_spin_tick(tid, &metadata);
  assert(!spin_on && taps.empty() && !batch.active);
  assert(!pgr_radius_spin_wants_hook());
  assert(!events.empty() && events.back().opcode == 19);
  assert(events.back().strings.size() == 2 &&
         events.back().strings[1].find("Rare Candy farm owns travel") != std::string::npos);

  // 2. An already-sent Area spin request is drained before Rare Candy may proceed. While it is
  // pending, Rare Candy waits and emits no result; after rejection, the batch is finished and the
  // next Rare Candy tick fails closed on the VGP conflict instead of issuing a second RPC.
  reset_fixture();
  bools[42] = 1;
  strings[32] = wire;
  int area_promise_object = 0;
  batch.active = true;
  batch.sent = clock_ms();
  batch.targets.resize(1);
  batch.targets[0].fort.id = "area-stop";
  batch.promise = Root(&area_promise_object);
  prime_rare(wire, 7);
  pgr_rare_candy_tick(tid, &metadata);
  assert(pgr_rare_candy_owns_session());
  assert(!rare.promise && !has_action(61));  // radius_spin_busy() held the handoff
  poll_rc = PGR_VR_PENDING;
  pgr_radius_spin_tick(tid, &metadata);
  assert(poll_calls == 1 && batch.active && batch.promise && !has_action(61));
  poll_rc = PGR_VR_REJECTED;
  pgr_radius_spin_tick(tid, &metadata);
  assert(poll_calls == 2 && batch.active && !batch.promise);
  pgr_radius_spin_tick(tid, &metadata);
  assert(!batch.active && taps.empty() && !spin_on);
  bools[37] = 1;  // VGP is still enabled: never race it with a Rare Candy FortSearch.
  rare.wait_until = 0;
  pgr_rare_candy_tick(tid, &metadata);
  assert(has_action(61));
  const FakeEvent &rare_error = events.back();
  assert(rare_error.opcode == 61 && rare_error.scalars.size() == 3 &&
         rare_error.scalars[0] == 7 && rare_error.scalars[1] == 0 &&
         rare_error.scalars[2] == PGR_RC_ERROR);
  pgr_rare_candy_stop(tid);
  pgr_radius_spin_stop(tid);
  assert(roots.empty());

  // 3. A transient stale snapshot neither cancels nor polls an in-flight Rare Candy request. A
  // fresh rejected result is then consumed exactly once with its original generation.
  reset_fixture();
  bools[42] = 1;
  strings[32] = wire;
  int rare_promise_object = 0;
  prime_rare(wire, 7, &rare_promise_object);
  rare.sent = clock_ms();
  fresh = false;
  pgr_rare_candy_tick(tid, &metadata);
  assert(rare.promise && poll_calls == 0 && !has_action(61));
  fresh = true;
  poll_rc = PGR_VR_REJECTED;
  pgr_rare_candy_tick(tid, &metadata);
  assert(!rare.promise && poll_calls == 1 && has_action(61));
  assert(events.back().scalars.size() == 3 && events.back().scalars[0] == 7 &&
         events.back().scalars[1] == 0 && events.back().scalars[2] == PGR_RC_REJECTED);
  pgr_rare_candy_stop(tid);
  assert(roots.empty());

  // 4. A target change cannot abandon an already-sent FortSearch and race a second request. The
  // old generation is revoked immediately, but its promise remains rooted and is drained first.
  reset_fixture();
  bools[42] = 1;
  strings[32] = wire;
  int old_rare_promise = 0;
  prime_rare(wire, 7, &old_rare_promise);
  rare.sent = clock_ms();
  const char *replacement = "RC1|8|40.001000000|-73.001000000|stop-next";
  strings[32] = replacement;
  pgr_rare_candy_tick(tid, &metadata);
  assert(rare.promise && rare.wire == wire && poll_calls == 0);
  assert(has_action(61) && events.back().scalars[0] == 7 &&
         events.back().scalars[2] == PGR_RC_OFF);
  poll_rc = PGR_VR_PENDING;
  pgr_rare_candy_tick(tid, &metadata);
  assert(rare.promise && poll_calls == 1);
  poll_rc = PGR_VR_REJECTED;  // a late rejection must not replace the terminal OFF result
  pgr_rare_candy_tick(tid, &metadata);
  assert(!rare.promise && poll_calls == 2);
  for (const auto &event : events) {
    if (event.opcode == 61 && !event.scalars.empty() && event.scalars[0] == 7)
      assert(event.scalars[2] == PGR_RC_OFF);  // no late result after revocation
  }
  const size_t event_count = events.size();
  pgr_rare_candy_tick(tid, &metadata);
  assert(rare.wire == replacement && rare.generation == 8 && !rare.promise);
  assert(events.size() == event_count);  // no duplicate OFF while adopting the replacement
  pgr_rare_candy_stop(tid);
  assert(roots.empty());

  // 5. Stopping the farm has the same drain rule: ownership remains held while the old request is
  // pending, then is released without a second OFF or a new Area spin request.
  reset_fixture();
  bools[42] = 1;
  strings[32] = wire;
  int stopping_promise = 0;
  prime_rare(wire, 7, &stopping_promise);
  rare.sent = clock_ms();
  bools[42] = 0;
  strings[32].clear();
  poll_rc = PGR_VR_PENDING;
  pgr_rare_candy_tick(tid, &metadata);
  assert(rare.promise && pgr_rare_candy_owns_session() && poll_calls == 0);
  const size_t stop_event_count = events.size();
  poll_rc = PGR_VR_DONE;  // an empty completed value must not be parsed after revocation
  pgr_rare_candy_tick(tid, &metadata);
  assert(!rare.promise && pgr_rare_candy_owns_session() && poll_calls == 1);
  assert(events.size() == stop_event_count);  // no late result after OFF
  pgr_rare_candy_tick(tid, &metadata);
  assert(!pgr_rare_candy_owns_session() && events.size() == stop_event_count);
  pgr_rare_candy_stop(tid);
  assert(roots.empty());

  std::cout << "PASS Rare Candy native handoff, request draining, and stale-snapshot protection\n";
  return 0;
}
