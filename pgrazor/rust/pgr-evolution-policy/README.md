# pgr-evolution-policy (Rust pilot)

Rust port of `pgrazor/native/batch_evolution_policy.h` — the batch-evolution
wire policy shared by `batch_evolution.cpp`, `evolve_transfer.cpp`,
`trade.cpp`, `gym_automation.cpp` and `gym_runtime.cpp`.

This is a **pilot with opt-in build wiring**. The production build still
compiles the C++ policy by default; this crate is linked only when
`PGRAZOR_RUST_EVOLUTION_POLICY=ON` (CMake) or
`pgrazor/native_build.py --rust-evolution-policy` is used. See
`docs/RUST.md` for the full study, the migration gates, and why this
module was chosen first.

## What it does

| C++ (production today) | Rust (this crate) |
| --- | --- |
| `valid_tag` — hand-rolled UTF-8 decoder, ~30 lines | `str::from_utf8` + char-class check |
| `parse` — manual cursor + overflow check | same state machine, checked arithmetic |
| `normalize_tag` — byte loop | `strip_prefix('#')` + `make_ascii_lowercase` (same bytes) |
| `reconciled_identity` | identical predicate |
| `Budget` — two `std::map`s, atomic reserve | two `HashMap`s, check-then-insert |

The safe core is `#[forbid(unsafe_code)]`. The only `unsafe` is the thin
`extern "C"` shim at the bottom of `src/lib.rs`; struct layouts are locked
between Rust and `include/pgr_evolution_policy_ffi.h` by static asserts on
both sides.

## Host tests (no NDK, no device)

```sh
# from this directory; rustup picks up ../rust-toolchain.toml automatically
cargo test
cargo clippy -- -D warnings
```

The test suite mirrors `batch_evolution_policy_test.cpp` case for case, so
the C++ file remains the oracle until both run in CI.

## Android build (opt-in wiring is in place)

Requires the pinned NDK (`android-ndk-r27d` / `27.3.13750724`, see
`pgrazor/native_build.py`) and `cargo-ndk`. `../build_evolution_policy.py`
resolves that same pinned NDK, runs cargo-ndk for both release ABIs, and
verifies + hashes the outputs:

```sh
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk
python ../build_evolution_policy.py
# -> android-jni-libs/arm64-v8a/libpgr_evolution_policy.a
# -> android-jni-libs/x86_64/libpgr_evolution_policy.a
```

The CMake option is wired in `pgrazor/native/CMakeLists.txt` (default OFF).
It imports the per-ABI staticlib above (or
`-DPGRAZOR_RUST_EVOLUTION_POLICY_LIB=<path>`), defines
`PGRAZOR_RUST_EVOLUTION_POLICY=1` for `pgrazor_core`, and links the library.
The usual entry point is the native pilot build:

```sh
PGRAZOR_NATIVE_PILOT=1 python pgrazor/native_build.py --rust-evolution-policy
```

That validates the staticlib exists for each ABI, passes the CMake option,
and records `rust_evolution_policy` + the staticlib SHA-256 in each ABI's
build receipt. `.so` size before/after this step is the go/no-go size gate
in `docs/RUST.md`.

`pgrazor/native/pgrazor.map` already exports only `JNI_OnLoad` and
`pgrazor_native_api`, so statically linked Rust symbols stay local and the
`EXPECTED_EXPORTS` guard in `native_build.py` is unaffected.

## C++ wrapper (landed, behind the macro)

`pgrazor/native/batch_evolution_policy.h` keeps its public API identical, so
the five callers do not change. With `PGRAZOR_RUST_EVOLUTION_POLICY` defined
the header forwards to this crate:

```cpp
#include "../rust/pgr-evolution-policy/include/pgr_evolution_policy_ffi.h"
// valid_tag(...)               -> pgr_evo_valid_tag(...)
// parse(...)                   -> pgr_evo_parse(...) then build std::string tag
// normalize_tag(...)           -> pgr_evo_normalize_tag (bytewise fallback
//                                 only for non-UTF-8 game strings)
// reconciled_identity(...)     -> pgr_evo_reconciled_identity(...)
// Budget::reserve(...)         -> opaque Rust handle; the public candy/items
//                                 maps mirror successful reservations because
//                                 production code and the C++ test read them
```

Without the macro, the original C++ implementations compile unchanged — that
is both the production default and the test oracle.

Rollout follows the repo's existing migration gates in
`docs/NATIVE_MIGRATION.md`: host tests → NDK build → device harness →
MuMu + physical Android spot-checks, with the C++ implementation kept
available behind the CMake option until the Rust path is device-verified.
