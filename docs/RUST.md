# Rust in PGRazor: study and pilot

**Short answer: yes, but selectively — and for safety and testability, not
speed.** PGRazor's hot paths are already native C++. Rust and C++ both compile
to LLVM machine code, and the per-call policy work Rust would take over
(parsing a settings string, checking a candy budget) is nanoseconds next to
the game calls those policies gate. The honest wins are: deleting
hand-rolled UTF-8/overflow-prone parsers, host-side `cargo test` without an
NDK or device, and fuzzable wire formats. The pilot crate in
`pgrazor/rust/pgr-evolution-policy/` proves the pattern on one module and is
now wired into the native build behind a default-OFF option; the production
build still compiles the C++ policy unless that option is explicitly enabled.

## What the codebase actually is today

Measured in this checkout (scoped counts):

| Layer | Size | Role |
| --- | --- | --- |
| Java controls (`pgrazor/src`) | 235 files, ~53k lines | Settings UI, overlays, lifecycle, persistence (`Control.java` bridge) |
| C++ native core (`pgrazor/native`, excl. tests) | 128 `.cpp`, ~77k lines; 174 headers, ~28k lines | Hosts 60–71 + manager70, hook engine (Dobby), IL2CPP metadata, catch/spin/VGP state machines |
| C++ native tests | 162 `*_test.cpp`, ~44k lines | Host/device harnesses per feature |
| Pure `*_policy.h` headers | 21 headers, ~3.7k lines | Decision logic with no game pointers — the Rust-shaped slice |
| ART bridges (`pgrazor/art`) + Zygisk loader | 3 `.cpp` files, ~440 lines (+ vendored LSPlant/Dobby) | Java method hooks, rooted injection |
| Python build/release tooling | ~110 files, ~13k lines | Packaging, signing, checks (`tools/check.py`, `pgrazor/*_build.py`) |
| Remaining JS runtime | 952 lines | Research probes only; production no longer ships Frida |
| Website | React/Vite (`website/`) | Docs site on GitHub Pages |

This matters because the JS→C++ migration already happened
(`docs/NATIVE_MIGRATION.md`): every production feature moved from Frida/Gum
JavaScript into `libpgrazor-core.so`, behind a versioned C function table,
with only `JNI_OnLoad` and `pgrazor_native_api` exported
(`pgrazor/native/pgrazor.map`, enforced by `EXPECTED_EXPORTS` in
`native_build.py`). A Rust rewrite would be a *second* migration of the same
layer. That is only worth it where Rust is actually better than C++17 —
pure logic — not where the first migration already landed (hooks, metadata,
game-object walking).

## Why "Rust is faster" barely applies here

- **Same backend.** Rust and Clang both emit LLVM IR. For the branchy,
  allocation-light integer/string work in a policy header, expect parity
  within noise. Nobody should migrate `auto_raid_policy.h` (895 lines)
  expecting frames to change.
- **The game dominates.** A hook callback spends its time calling the
  original game function and reading IL2CPP objects. Policy arithmetic
  around it is unmeasurable end-to-end.
- **Call frequency is human-scale.** Wire parsers run once per
  Java→native command; budgets run per candidate scan. These are not
  per-frame inner loops.
- **Where Rust *is* faster in practice:** developer time. Hand-decoding
  UTF-8 in C++ was ~30 lines that had to be *proved* right; in Rust it is
  `str::from_utf8`, correct by construction. Integer overflow is a panic in
  debug and explicit `checked_*` in release instead of silent wraparound.
  HOST tests (`cargo test`) run in milliseconds with no NDK, emulator or
  device — versus today's per-feature NDK harnesses.

## Candidate ranking

### Tier 1 — pilot now (pure, oracle-tested, shared)

| Module | Why |
| --- | --- |
| `batch_evolution_policy.h` (128 lines) | **Done as the pilot.** Hand-rolled UTF-8 validation, overflow-capped token parse, atomic budget. Already has a thorough C++ test that ports 1:1. Used by 5 production files, so the FFI wrapper shape gets exercised properly. |
| Other `*_policy.h` parsers/state machines (next, smallest first) | Same shape: `incense_guard_policy.h` (25), `evolve_transfer_policy.h` (42), `transfer_policy.h` (62), `vgp_policy.h` (150), `battle_tactics.h` (179), `battle_counter.h` (163), `buddy_emotion_policy.h` (158), `dailies_policy.h`, `nearby_policy.h`, `research_policy.h`, `shiny_scan_policy.h`, `remote_gym_policy.h` … then the larger `auto_gym` (197), `auto_rocket` (190), `auto_max` (247), `gym_repeat` (247), and `auto_raid_policy.h` (895) last. |

Rule of thumb: if the header compiles without a single `void*` pointing at a
game object, it is a Rust candidate. If it needs Dobby, LSPlant, JNIEnv or
IL2CPP metadata, it is not.

### Tier 2 — possible later, only with a concrete reason

- **New policy modules** written after the pilot: safe Rust is the better
  default for new pure logic, with a C ABI from day one.
- **Fuzzing** the Java→native wire parsers (`cargo-fuzz`/libFuzzer): the
  strings cross a trust-ish boundary and are hand-parsed in several places.
  This is a genuine safety upgrade C++ cannot match cheaply.
- **Dev tools** (`tools/*.py`): a single static binary would end
  venv/SDK-per-machine friction, but the Python tools mostly orchestrate
  the Android SDK, signing and GitHub releases. Porting them is months of
  work for zero user-visible gain. Skip unless a tool becomes a bottleneck.

### Tier 3 — keep as-is

| Area | Why not Rust |
| --- | --- |
| Hook engine, Dobby/LSPlant integration (`hook_engine.cpp`, `pgrazor/art`) | Both libraries are C++; trampolines and ART entry patching are raw-memory operations. In Rust this is all `unsafe` FFI anyway — same risk, more friction, RTTI/exception interop lost. |
| Hosts 60–71, metadata/schema walkers | The code manipulates raw pointers to game objects whose layout is version-locked (`docs/ARCHITECTURE.md` compatibility boundaries). Rust adds no safety where every value is an untrusted `*mut c_void`; it would only add a translation layer. |
| Java UI/settings (53k lines) | Android Views/lifecycle belong to Java/Kotlin. JNI wrappers around Rust for widgets would be strictly worse. |
| Zygisk loader (`pgrazor/zygisk/loader.cpp`) | One small C++ file against the C++ `zygisk.hpp` ABI. No performance problem exists to solve. |
| Build/packaging Python | Already deterministic and pinned (NDK, Dobby SHA-256). A Rust rewrite risks the release pipeline for no speed that matters. |
| Website | React/Vite; WASM would add size and complexity to a docs site. |

## The pilot

`pgrazor/rust/pgr-evolution-policy/` is a std-only crate (no external
dependencies, so it builds offline against the pinned toolchain in
`pgrazor/rust/rust-toolchain.toml`):

- `src/lib.rs` — safe core (`#[forbid(unsafe_code)]`) porting `valid_tag`,
  `parse`, `normalize_tag`, `reconciled_identity` and `Budget` exactly,
  plus the `extern "C"` shim (the crate's only `unsafe`), plus tests
  mirrored case-for-case from `batch_evolution_policy_test.cpp`.
- `include/pgr_evolution_policy_ffi.h` — C/C++ header; layouts locked by
  static asserts on both sides (verified against the host compilers).
- `README.md` — host-test commands, the `cargo-ndk` cross-build helper, and
  the opt-in native-build commands.
- `pgrazor/rust/build_evolution_policy.py` — resolves the pinned NDK (same
  resolution as `native_build.py`), builds both ABI staticlibs, and prints
  their sizes/SHA-256.

Verified in this environment: the C++ oracle test passes unchanged (both the
default build and a stub-backed build of the new wrapper header in Rust
mode), and the FFI header compiles clean (C11 and C++17, `-Werror`) with the
asserted offsets (`PgrEvoCommand` 80 bytes, tag @14; `PgrEvoCandidate`
40 bytes). Not yet verified here: `cargo test`/`cargo clippy`, the
`cargo-ndk` cross-build, the linked `.so` size delta, and any device harness
— this sandbox has no Rust toolchain (`cargo: command not found`), no NDK
and no device. First steps on a dev machine are `cargo test` in the crate
directory, then `python pgrazor/rust/build_evolution_policy.py` — or run
the GitHub Actions workflows below, which do all of it on a hosted Windows
runner with the same pinned setup as the Android release workflow.

## Integration path (following the repo's own migration gates)

Status: step 2's wiring is landed (default OFF). The separate GitHub
Actions proof build below had its first fully green run (Actions run
52798051447): `cargo test`, Clippy, both ABI staticlibs, the baseline and
Rust-linked `libpgrazor-core.so`, and the artifact upload all pass. What
remains is step 3: a physical-device/emulator pass before Rust may become
the default or enter a release APK.

**GitHub Actions (no local PC needed):**

- `.github/workflows/rust-native-build.yml` — manual run, and also
  auto-starts on pushes to the pilot branch (GitHub cannot manually
  dispatch a workflow that exists only on a feature branch); mirrors the
  release workflow's pinned setup (NDK 27.3.13750724, pip CMake/Ninja,
  `prepare_native.py --download`), installs rustup + cargo-ndk, runs
  `cargo test` + Clippy, builds both ABI staticlibs, builds the default
  C++ `libpgrazor-core.so` (arm64 size baseline) and the Rust-linked one,
  prints a size comparison in the run summary, and uploads libraries,
  receipts and staticlibs as the `PGRazor-rust-native` artifact.
- `.github/workflows/release.yml` (the signed Android APK release build) is
  **intentionally untouched** — byte-for-byte identical to before. The Rust
  proof build above is fully separate; linking Rust into playable APKs via
  that workflow is a later, separate decision after the device pass.

1. **Host:** `cargo test` + `cargo clippy` green in
   `pgrazor/rust/pgr-evolution-policy/` (locally or via the Actions
   workflow above); keep the C++ test running as oracle until both are in
   CI (`tools/check.py` gains a cargo step only once the toolchain is
   pinned in CI like the NDK is).
2. **Build (wired, default OFF):** `python pgrazor/rust/build_evolution_policy.py`
   produces the `cargo-ndk` staticlibs for `arm64-v8a` + `x86_64`;
   `PGRAZOR_NATIVE_PILOT=1 python pgrazor/native_build.py --rust-evolution-policy`
   links the selected ABI staticlib into `pgrazor_core` (CMake option
   `PGRAZOR_RUST_EVOLUTION_POLICY`, macro defined only for that target).
   `pgrazor.map` already keeps Rust symbols local, so `EXPECTED_EXPORTS` is
   unaffected, and the build receipt records the staticlib SHA-256. Measure
   the `.so` size delta on a real build (panic=abort + LTO are set; expect
   some growth from the std runtime — if it is unacceptable, that is a
   legitimate reason to stop here). The Actions workflow prints this delta.
3. **Device:** existing native harness for the module, then MuMu +
   physical-Android spot-checks. Remember MuMu loads the ARM64 library
   inside translation — a Rust staticlib linked into that same ARM64 `.so`
   introduces no new risk class, but it still needs the device pass, per
   `docs/NATIVE_MIGRATION.md` ("compiling a module does not mark its
   gameplay behavior verified").
4. **Cut over (wrapper landed):** `batch_evolution_policy.h` already becomes
   a thin wrapper with an identical API when the macro is defined, so
   `batch_evolution.cpp`, `evolve_transfer.cpp`, `trade.cpp`,
   `gym_automation.cpp` and `gym_runtime.cpp` do not change. The 1,500 ms
   startup grace and all other compatibility boundaries in
   `docs/ARCHITECTURE.md` are untouched — this layer sits below them.

## Costs and risks, honestly

- **Size/time:** std static linking grows `libpgrazor-core.so` somewhat and
  slows the native build. Measure before committing.
- **Toolchain pinning:** the repo pins everything (NDK 27.3.13750724, Dobby
  by SHA-256). Rust needs the same treatment: `rust-toolchain.toml` now,
  exact version + CI install step after the first green Android build,
  and confirmation that the pinned rustc accepts NDK r27d sysroots.
- **FFI surface:** every ported module adds a small unsafe shim. The pilot
  keeps it to ~8 functions with null/overflow handling spelled out; larger
  modules (auto_raid) need their state designed as opaque handles from the
  start, not transliterated member-by-member.
- **Contributor pool:** the codebase is Java/C++/Python today. Each Rust
  module is one more language a contributor must read. That argues for
  few, well-chosen modules — parsers and budgets — not a sprawling port.

## Recommendation (current position)

1. Run `cargo test` + `cargo clippy` on the pilot (dev machine or the
   `Rust native build (pilot)` Actions workflow); fix anything they flag.
2. Cross-build with `python pgrazor/rust/build_evolution_policy.py`, build
   the pilot with `native_build.py --rust-evolution-policy` (default still
   OFF), record the `.so` size delta, and run the existing batch-evolution
   harness on a device. The Actions workflow does everything except the
   device harness. (Wiring Rust into a full release APK is a separate,
   later step; the proof build above produces .so files only, and the
   signed release workflow remains untouched until then.)
3. Only after that device pass, flip the default or port the next two or
   three smallest parser-style policies (`incense_guard`,
   `evolve_transfer`/`transfer`, `vgp`) the same way.
4. Leave hooks, metadata, hosts, Java UI, Zygisk and packaging in their
   current languages indefinitely.
