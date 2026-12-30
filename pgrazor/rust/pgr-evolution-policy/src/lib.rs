//! PGRazor batch-evolution policy, in Rust.
//!
//! This is a 1:1 port of `pgrazor/native/batch_evolution_policy.h`. The safe
//! core in [`policy`] is `#[forbid(unsafe_code)]`; the only `unsafe` in the
//! crate is the small `extern "C"` shim at the bottom that lets the existing
//! C++ callers (`batch_evolution.cpp`, `evolve_transfer.cpp`, `trade.cpp`,
//! `gym_automation.cpp`, `gym_runtime.cpp`) keep calling the same functions
//! through a thin wrapper header.
//!
//! Parity contract: every behavioural check in
//! `batch_evolution_policy_test.cpp` is mirrored in the `#[cfg(test)]` module
//! below, including the edge cases the C++ hand-rolled UTF-8 validator
//! handled manually (overlong encodings, surrogates, control code points).
//! Replacing that validator with `core::str::from_utf8` deletes ~30 lines of
//! error-prone decoding and makes the whole class of UTF-8 bugs impossible
//! rather than merely unlikely.

// The `extern "C"` shim below is a safe-signature C ABI by design: every raw
// pointer is null-checked and documented with a `# Safety` contract, so the
// pointer-dereference lint is allowed for the shim (also repeated per-function
// below, since CLI `-D warnings` outranks crate-level allows).
#![allow(clippy::not_unsafe_ptr_arg_deref)]

/// Pure policy logic. No FFI, no pointers, no unsafe.
#[forbid(unsafe_code)]
pub mod policy {
    use std::collections::HashMap;

    /// A parsed batch-evolution command (`1|token|mode|tag` or
    /// `2|token|mode|remove_tag|tag` on the wire).
    #[derive(Debug, Clone, PartialEq, Eq)]
    pub struct Command {
        pub token: i64,
        pub mode: i32,
        pub remove_tag: bool,
        pub tag: String,
    }

    /// Accept 1..=64 bytes of well-formed UTF-8, excluding Unicode control
    /// code points and the wire delimiter `|`.
    ///
    /// Equivalent to the C++ `valid_tag`, which decoded UTF-8 by hand.
    /// `from_utf8` rejects overlong forms, surrogates and code points above
    /// U+10FFFF exactly as the manual decoder did.
    pub fn valid_tag(data: &[u8]) -> bool {
        if data.is_empty() || data.len() > 64 {
            return false;
        }
        let Ok(text) = std::str::from_utf8(data) else {
            return false;
        };
        text.chars()
            .all(|c| c >= '\u{20}' && !('\u{7f}'..='\u{9f}').contains(&c) && c != '|')
    }

    /// Parse a wire command. Returns `None` for exactly the inputs the C++
    /// `parse` rejected (see the mirrored test suite).
    pub fn parse(data: &[u8]) -> Option<Command> {
        if data.len() < 7 {
            return None;
        }
        let version = data[0];
        if version != b'1' && version != b'2' {
            return None;
        }
        if data[1] != b'|' {
            return None;
        }

        // Token: unsigned decimal digits, must fit in i64 (C++ capped the
        // token at INT64_MAX). Checked arithmetic, never wrapping.
        let mut i = 2usize;
        let mut token: u64 = 0;
        let mut digits = 0usize;
        while i < data.len() && data[i].is_ascii_digit() {
            let digit = u64::from(data[i] - b'0');
            token = token.checked_mul(10)?.checked_add(digit)?;
            if token > i64::MAX as u64 {
                return None;
            }
            digits += 1;
            i += 1;
        }
        if digits == 0 {
            return None;
        }

        // mode: one digit 0..=2 between two delimiters. The C++ check
        // (`end - cursor < 4` at the delimiter) guarantees at least one tag
        // byte follows.
        if data.len() - i < 4 || data[i] != b'|' {
            return None;
        }
        let mode_char = data[i + 1];
        if !(b'0'..=b'2').contains(&mode_char) || data[i + 2] != b'|' {
            return None;
        }
        let mode = i32::from(mode_char - b'0');
        i += 3;

        // v2 only: remove-tag flag 0/1 between delimiters.
        let mut remove_tag = false;
        if version == b'2' {
            if data.len() - i < 3 || (data[i] != b'0' && data[i] != b'1') || data[i + 1] != b'|' {
                return None;
            }
            remove_tag = data[i] == b'1';
            i += 2;
        }

        let tag_bytes = &data[i..];
        if !valid_tag(tag_bytes) || (mode != 0 && token == 0) {
            return None;
        }
        // valid_tag already proved UTF-8, so this cannot fail; keep the
        // fallibility explicit instead of unwrapping across the FFI seam.
        let tag = std::str::from_utf8(tag_bytes).ok()?.to_owned();

        Some(Command {
            token: token as i64,
            mode,
            remove_tag,
            tag,
        })
    }

    /// Strip at most one leading `#` and ASCII-lowercase, exactly like the
    /// C++ `normalize_tag` (which only touched `A`-`Z` bytes; non-ASCII
    /// tag text is preserved byte-for-byte).
    pub fn normalize_tag(tag: &str) -> String {
        let stripped = tag.strip_prefix('#').unwrap_or(tag);
        let mut normalized = stripped.to_owned();
        normalized.make_ascii_lowercase();
        normalized
    }

    /// The caller substitutes `original_id` for a partial response before
    /// checking. A replacement is confirmed only after the original ID
    /// leaves inventory. Mirrors C++ `reconciled_identity`.
    #[allow(clippy::too_many_arguments)]
    pub fn reconciled_identity(
        original_id: u64,
        result_id: u64,
        target: i32,
        original_present: bool,
        original_species: i32,
        result_present: bool,
        result_species: i32,
    ) -> bool {
        if original_id == 0 || result_id == 0 || target <= 0 {
            return false;
        }
        if result_id == original_id {
            return original_present && original_species == target;
        }
        !original_present && result_present && result_species == target
    }

    #[derive(Debug, Clone, Copy, PartialEq, Eq)]
    pub struct Candidate {
        pub id: u64,
        pub species: i32,
        pub target: i32,
        pub form: i32,
        pub family: i32,
        pub candy: i32,
        pub item: i32,
        pub item_count: i32,
    }

    /// Candy/item spending budget with atomic reservation: a failed
    /// `reserve` leaves both maps untouched. Mirrors C++ `Budget`.
    #[derive(Debug, Default, Clone, PartialEq, Eq)]
    pub struct Budget {
        candy: HashMap<i32, i64>,
        items: HashMap<i32, i64>,
    }

    impl Budget {
        pub fn new() -> Budget {
            Budget {
                candy: HashMap::new(),
                items: HashMap::new(),
            }
        }

        /// Candy already reserved for `family` (0 if none).
        pub fn candy_used(&self, family: i32) -> i64 {
            self.candy.get(&family).copied().unwrap_or(0)
        }

        /// Whether any candy has been reserved for `family`.
        /// (C++ tests used `map.at()`, which throws when absent.)
        pub fn has_candy(&self, family: i32) -> bool {
            self.candy.contains_key(&family)
        }

        /// Items already reserved for `item` (0 if none).
        pub fn item_used(&self, item: i32) -> i64 {
            self.items.get(&item).copied().unwrap_or(0)
        }

        /// Whether any of `item` has been reserved.
        pub fn has_item(&self, item: i32) -> bool {
            self.items.contains_key(&item)
        }

        pub fn reserve(&mut self, candidate: &Candidate, candy_stock: i32, item_stock: i32) -> bool {
            if candidate.id == 0
                || candidate.species <= 0
                || candidate.target <= 0
                || candidate.family <= 0
                || candidate.form < 0
                || candidate.candy < 0
                || candidate.item < 0
                || candidate.item_count < 0
                || candy_stock < 0
                || item_stock < 0
                || (candidate.item_count > 0 && candidate.item == 0)
            {
                return false;
            }

            let candy_used = self.candy_used(candidate.family);
            if candy_used < 0
                || candy_used > i64::from(candy_stock)
                || i64::from(candidate.candy) > i64::from(candy_stock) - candy_used
            {
                return false;
            }

            let mut item_used: i64 = 0;
            if candidate.item_count > 0 {
                item_used = self.item_used(candidate.item);
                if item_used < 0
                    || item_used > i64::from(item_stock)
                    || i64::from(candidate.item_count) > i64::from(item_stock) - item_used
                {
                    return false;
                }
            }

            // All checks passed: only now mutate, so failure is atomic.
            if candidate.candy > 0 {
                self.candy
                    .insert(candidate.family, candy_used + i64::from(candidate.candy));
            }
            if candidate.item_count > 0 {
                self.items
                    .insert(candidate.item, item_used + i64::from(candidate.item_count));
            }
            true
        }
    }

    // ------------------------------------------------------------------
    // Tests mirrored 1:1 from pgrazor/native/batch_evolution_policy_test.cpp
    // so the C++ oracle keeps guarding the Rust port until both can run
    // side by side in CI. Run with: cargo test
    // ------------------------------------------------------------------
    #[cfg(test)]
    mod tests {
        use super::*;

        fn accepts(wire: &[u8]) -> bool {
            parse(wire).is_some()
        }

        fn candidate(id: u64) -> Candidate {
            Candidate {
                id,
                species: 1,
                target: 2,
                form: 0,
                family: 10,
                candy: 12,
                item: 5,
                item_count: 1,
            }
        }

        #[test]
        fn parse_v1_and_v2_wire_format() {
            let command = parse(b"1|42|1|#Evolve").expect("preview command");
            assert_eq!(command.token, 42);
            assert_eq!(command.mode, 1);
            assert_eq!(command.tag, "#Evolve");
            assert!(!command.remove_tag);
            assert_eq!(normalize_tag(&command.tag), "evolve");

            assert!(accepts(b"1|0|0|Evolve"), "idle token zero");

            let command = parse(b"2|42|1|0|Evolve").expect("v2 removal off");
            assert_eq!(command.token, 42);
            assert_eq!(command.mode, 1);
            assert!(!command.remove_tag);
            assert_eq!(command.tag, "Evolve");

            let command = parse(b"2|42|2|1|#Evolve").expect("v2 removal on");
            assert_eq!(command.token, 42);
            assert_eq!(command.mode, 2);
            assert!(command.remove_tag);
            assert_eq!(command.tag, "#Evolve");

            assert!(accepts(b"2|0|0|0|Evolve"), "v2 idle token zero");
        }

        #[test]
        fn parse_rejects_malformed_wire() {
            assert!(!accepts(b"2|0|2|1|Evolve"), "v2 active token zero");
            assert!(!accepts(b"2|1|1|Evolve"), "v2 missing flag");
            assert!(!accepts(b"2|1|1||Evolve"), "v2 missing flag");
            let invalid_flags: [&[u8]; 4] = [
                b"2|1|1|2|Evolve",
                b"2|1|1|x|Evolve",
                b"2|1|1|00|Evolve",
                b"2|1|1|-1|Evolve",
            ];
            for wire in invalid_flags {
                assert!(!accepts(wire), "v2 invalid flag: {wire:?}");
            }
            assert!(!accepts(b"2|1|1|1|"), "v2 empty tag");
            assert!(!accepts(b"2|1|1|1|Bad|Tag"), "v2 delimited tag");

            let tag64 = format!("2|1|1|1|{}", "a".repeat(64));
            assert!(accepts(tag64.as_bytes()), "v2 tag 64 UTF-8 bytes");
            let tag65 = format!("2|1|1|1|{}", "a".repeat(65));
            assert!(!accepts(tag65.as_bytes()), "v2 tag over 64 UTF-8 bytes");

            let multibyte = "\u{e9}".repeat(32); // 32 x 2-byte 'é' = 64 bytes
            assert!(
                accepts(format!("2|1|1|1|{multibyte}").as_bytes()),
                "v2 multibyte tag 64 bytes"
            );
            assert!(
                !accepts(format!("2|1|1|1|{multibyte}\u{e9}").as_bytes()),
                "v2 multibyte tag over 64 bytes"
            );
            assert!(!accepts(b"2|1|1|1|Bad\nTag"), "v2 control character");

            assert!(accepts(b"1|9223372036854775807|2|Evolve"), "maximum signed token");
            assert!(!accepts(b"1|9223372036854775808|2|Evolve"), "token overflow");
            assert!(!accepts(b"1|0|1|Evolve"), "active token zero");
            assert!(!accepts(b"3|1|1|Evolve"), "version");
            assert!(!accepts(b"1|1|3|Evolve"), "mode");
            assert!(!accepts(b"1|-1|1|Evolve"), "unsigned token only");
            assert!(!accepts(b"1|+1|1|Evolve"), "unsigned token only");
            assert!(!accepts(b"1|1|1|"), "empty tag");
            assert!(!accepts(b"1|1|1|Bad|Tag"), "delimited tag");
            assert!(!accepts(b"1|1|1|Bad\nTag"), "control character");
            assert!(!accepts(b"1|1|1|Bad\tTag"), "tab is a control character");
            let long_tag = format!("1|1|1|{}", "a".repeat(65));
            assert!(!accepts(long_tag.as_bytes()), "tag byte limit");
            assert!(!accepts(b"1|1|1|\xC0\xAF"), "invalid UTF-8 (overlong)");
            assert!(!accepts(b"1|1|1|\xED\xA0\x80"), "invalid UTF-8 (surrogate)");
            assert!(accepts("1|1|1|\u{e9}".as_bytes()), "valid UTF-8");
            assert!(parse(b"").is_none(), "empty buffer (C++ null/0 case)");
            assert!(parse(b"1|1|1").is_none(), "truncated wire");
        }

        #[test]
        fn normalize_is_ascii_only() {
            assert_eq!(normalize_tag("#Evolve"), "evolve");
            assert_eq!(normalize_tag("Evolve"), "evolve");
            assert_eq!(normalize_tag("##Evolve"), "#evolve", "strips one '#'");
            // Byte-level parity with the C++ loop: non-ASCII bytes untouched.
            assert_eq!(normalize_tag("\u{c4}VOLVE"), "\u{c4}volve");
        }

        #[test]
        fn reconciled_identity_cases() {
            assert!(reconciled_identity(10, 10, 2, true, 2, true, 2), "same ID updated");
            assert!(!reconciled_identity(10, 10, 2, true, 1, true, 1), "same ID not updated");
            assert!(reconciled_identity(10, 11, 2, false, 0, true, 2), "replacement, old ID gone");
            assert!(!reconciled_identity(10, 11, 2, true, 1, true, 2), "replacement while old ID remains");
            assert!(!reconciled_identity(10, 11, 2, false, 0, true, 3), "replacement wrong species");
            assert!(!reconciled_identity(10, 11, 2, false, 0, false, 0), "replacement missing");
            assert!(!reconciled_identity(10, 0, 2, true, 2, false, 0), "zero result ID");
            assert!(!reconciled_identity(0, 11, 2, false, 0, true, 2), "zero original ID");
            assert!(!reconciled_identity(10, 10, 0, true, 2, true, 2), "zero target");
        }

        #[test]
        fn budget_reservation_is_atomic() {
            let mut budget = Budget::new();
            let first = candidate(1);
            let mut second = candidate(2);
            second.species = 2;
            second.target = 3;
            second.candy = 8;

            assert!(budget.reserve(&first, 20, 2), "first reservation");
            assert!(budget.reserve(&second, 20, 2), "shared family and item stocks");
            assert_eq!(budget.candy_used(10), 20);
            assert_eq!(budget.item_used(5), 2);

            let mut third = candidate(3);
            third.candy = 1;
            let candy_before = budget.clone();
            assert!(!budget.reserve(&third, 20, 3), "candy exhausted");
            assert_eq!(budget, candy_before, "failed candy reserve is atomic");

            third.candy = 0;
            assert!(!budget.reserve(&third, 20, 2), "item exhausted");
            assert_eq!(budget, candy_before, "failed item reserve is atomic");

            let mut other = candidate(4);
            other.family = 11;
            other.candy = 10;
            assert!(budget.reserve(&other, 10, 3), "separate family shares item stock");
            assert_eq!(budget.item_used(5), 3, "shared item use across families");

            other.id = 0;
            assert!(!budget.reserve(&other, 10, 4), "invalid candidate ID");
            other.id = 5;
            other.target = 0;
            assert!(!budget.reserve(&other, 10, 4), "invalid target");
            assert_eq!(budget.item_used(5), 3, "invalid candidate leaves budget unchanged");

            // Extra hardening beyond the C++ oracle: negative stock and an
            // item cost with no item id are rejected without mutation.
            let before = budget.clone();
            assert!(!budget.reserve(&candidate(9), -1, 4), "negative candy stock");
            let mut no_item = candidate(10);
            no_item.item = 0;
            assert!(!budget.reserve(&no_item, 10, 4), "item_count without item id");
            assert_eq!(budget, before);
        }
    }
}

// ======================================================================
// FFI shim: the crate's only unsafe code. Layouts are documented in
// include/pgr_evolution_policy_ffi.h and locked with static asserts there;
// functions return u8 booleans (0/1) instead of Rust `bool`.
// ======================================================================

use policy::{reconciled_identity, Budget, Candidate, Command};

/// C layout of `PgrEvoCommand` (80 bytes; see the C header for offsets).
#[repr(C)]
pub struct PgrEvoCommand {
    pub token: i64,
    pub mode: i32,
    pub remove_tag: u8,
    pub tag_len: u8,
    pub tag: [u8; 64],
}

/// C layout of `PgrEvoCandidate` (40 bytes; mirrors C++ `Candidate` order).
#[repr(C)]
#[derive(Clone, Copy)]
pub struct PgrEvoCandidate {
    pub id: u64,
    pub species: i32,
    pub target: i32,
    pub form: i32,
    pub family: i32,
    pub candy: i32,
    pub item: i32,
    pub item_count: i32,
}

impl From<&PgrEvoCandidate> for Candidate {
    fn from(c: &PgrEvoCandidate) -> Candidate {
        Candidate {
            id: c.id,
            species: c.species,
            target: c.target,
            form: c.form,
            family: c.family,
            candy: c.candy,
            item: c.item,
            item_count: c.item_count,
        }
    }
}

/// Opaque budget handle. C++ only ever holds the pointer returned by
/// `pgr_evo_budget_new` and passes it back to these functions.
#[repr(C)]
pub struct PgrEvoBudget {
    inner: Budget,
}

fn slice_or_none<'a>(data: *const u8, len: usize) -> Option<&'a [u8]> {
    if data.is_null() {
        return None;
    }
    // Safety: the caller guarantees `len` readable bytes at `data`
    // (see the safety contract on each exported function).
    Some(unsafe { std::slice::from_raw_parts(data, len) })
}

/// `valid_tag` over a raw buffer. Returns 0 for null/`len == 0`.
///
/// # Safety
/// `data` must be readable for `len` bytes, or null.
#[no_mangle]
pub extern "C" fn pgr_evo_valid_tag(data: *const u8, len: usize) -> u8 {
    match slice_or_none(data, len) {
        Some(bytes) => u8::from(policy::valid_tag(bytes)),
        None => 0,
    }
}

/// `parse` into a caller-provided `PgrEvoCommand`. `out` is written only on
/// success, matching the C++ behaviour of leaving the destination untouched
/// on failure.
///
/// # Safety
/// `data` must be readable for `len` bytes (or null); `out` must be writable
/// for a `PgrEvoCommand` (or null, which yields 0).
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[no_mangle]
pub extern "C" fn pgr_evo_parse(data: *const u8, len: usize, out: *mut PgrEvoCommand) -> u8 {
    if out.is_null() {
        return 0;
    }
    let Some(bytes) = slice_or_none(data, len) else {
        return 0;
    };
    let Some(command) = policy::parse(bytes) else {
        return 0;
    };
    let mut tag = [0u8; 64];
    tag[..command.tag.len()].copy_from_slice(command.tag.as_bytes());
    // Safety: `out` was checked non-null and the caller guarantees it is
    // writable for one PgrEvoCommand.
    unsafe {
        (*out).token = command.token;
        (*out).mode = command.mode;
        (*out).remove_tag = u8::from(command.remove_tag);
        (*out).tag_len = command.tag.len() as u8;
        (*out).tag = tag;
    }
    1
}

/// `normalize_tag` into a caller buffer (no NUL terminator is written).
/// Returns 0 without writing if `data` is not valid UTF-8 or `out_cap` is
/// smaller than the normalized length. `out_len` may be null.
///
/// # Safety
/// `data` readable for `len` bytes; `out` writable for `out_cap` bytes;
/// `out_len` writable for one `usize` when non-null.
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[no_mangle]
pub extern "C" fn pgr_evo_normalize_tag(
    data: *const u8,
    len: usize,
    out: *mut u8,
    out_cap: usize,
    out_len: *mut usize,
) -> u8 {
    let Some(bytes) = slice_or_none(data, len) else {
        return 0;
    };
    let Ok(text) = std::str::from_utf8(bytes) else {
        return 0;
    };
    let normalized = policy::normalize_tag(text);
    if normalized.len() > out_cap || (!normalized.is_empty() && out.is_null()) {
        return 0;
    }
    // Safety: capacity checked above; `out` non-null when len > 0.
    unsafe {
        if !normalized.is_empty() {
            std::ptr::copy_nonoverlapping(normalized.as_ptr(), out, normalized.len());
        }
        if !out_len.is_null() {
            *out_len = normalized.len();
        }
    }
    1
}

/// `reconciled_identity` with u8 booleans. No pointers involved.
///
/// # Safety
/// None required beyond ordinary scalars; kept `extern "C"` for symmetry.
#[no_mangle]
pub extern "C" fn pgr_evo_reconciled_identity(
    original_id: u64,
    result_id: u64,
    target: i32,
    original_present: u8,
    original_species: i32,
    result_present: u8,
    result_species: i32,
) -> u8 {
    u8::from(reconciled_identity(
        original_id,
        result_id,
        target,
        original_present != 0,
        original_species,
        result_present != 0,
        result_species,
    ))
}

/// Allocate an empty budget. Never returns null (allocation failure aborts,
/// as in the C++ `new` path).
///
/// # Safety
/// No pointers are involved; the caller owns the returned handle and must
/// eventually pass it to `pgr_evo_budget_free`.
#[no_mangle]
pub extern "C" fn pgr_evo_budget_new() -> *mut PgrEvoBudget {
    Box::into_raw(Box::new(PgrEvoBudget {
        inner: Budget::new(),
    }))
}

/// Free a budget from `pgr_evo_budget_new`. Null is a no-op.
///
/// # Safety
/// `budget` must be null or a live pointer from `pgr_evo_budget_new` that
/// is not used afterwards.
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[no_mangle]
pub extern "C" fn pgr_evo_budget_free(budget: *mut PgrEvoBudget) {
    if !budget.is_null() {
        // Safety: caller contract above.
        unsafe {
            drop(Box::from_raw(budget));
        }
    }
}

/// `Budget::reserve`. Returns 0 for null pointers or a rejected candidate.
///
/// # Safety
/// `budget` must be a live `pgr_evo_budget_new` pointer (or null);
/// `candidate` must point to a valid `PgrEvoCandidate` (or null).
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[no_mangle]
pub extern "C" fn pgr_evo_budget_reserve(
    budget: *mut PgrEvoBudget,
    candidate: *const PgrEvoCandidate,
    candy_stock: i32,
    item_stock: i32,
) -> u8 {
    if budget.is_null() || candidate.is_null() {
        return 0;
    }
    // Safety: caller contract above.
    unsafe {
        let candidate = Candidate::from(&*candidate);
        u8::from((*budget).inner.reserve(&candidate, candy_stock, item_stock))
    }
}

/// Reserved candy for `family`; `*found` (when non-null) reports whether
/// the family has any reservation, mirroring C++ `map.at()` presence.
///
/// # Safety
/// `budget` must be null or a live `pgr_evo_budget_new` handle; `found`
/// must be writable for one byte when non-null.
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[no_mangle]
pub extern "C" fn pgr_evo_budget_candy_used(
    budget: *const PgrEvoBudget,
    family: i32,
    found: *mut u8,
) -> i64 {
    if budget.is_null() {
        if !found.is_null() {
            // Safety: caller guarantees `found` is writable when non-null.
            unsafe {
                *found = 0;
            }
        }
        return 0;
    }
    // Safety: caller contract for `budget` as in reserve.
    let budget = unsafe { &(*budget).inner };
    if !found.is_null() {
        // Safety: as above.
        unsafe {
            *found = u8::from(budget.has_candy(family));
        }
    }
    budget.candy_used(family)
}

/// Reserved items for `item`; see `pgr_evo_budget_candy_used`.
///
/// # Safety
/// Same contract as `pgr_evo_budget_candy_used`.
///
/// # Safety
/// Same contract as `pgr_evo_budget_candy_used`.
#[allow(clippy::not_unsafe_ptr_arg_deref)]
#[no_mangle]
pub extern "C" fn pgr_evo_budget_item_used(
    budget: *const PgrEvoBudget,
    item: i32,
    found: *mut u8,
) -> i64 {
    if budget.is_null() {
        if !found.is_null() {
            // Safety: caller guarantees `found` is writable when non-null.
            unsafe {
                *found = 0;
            }
        }
        return 0;
    }
    // Safety: caller contract for `budget` as in reserve.
    let budget = unsafe { &(*budget).inner };
    if !found.is_null() {
        // Safety: as above.
        unsafe {
            *found = u8::from(budget.has_item(item));
        }
    }
    budget.item_used(item)
}

#[cfg(test)]
mod ffi_tests {
    use super::*;

    #[test]
    fn ffi_parse_round_trip() {
        let wire = b"2|42|2|1|#Evolve";
        let mut out = PgrEvoCommand {
            token: -1,
            mode: -1,
            remove_tag: 9,
            tag_len: 0,
            tag: [0u8; 64],
        };
        assert_eq!(pgr_evo_parse(wire.as_ptr(), wire.len(), &mut out), 1);
        assert_eq!(out.token, 42);
        assert_eq!(out.mode, 2);
        assert_eq!(out.remove_tag, 1);
        assert_eq!(&out.tag[..out.tag_len as usize], b"#Evolve");

        // Failure leaves `out` untouched.
        let bad = b"3|42|2|1|#Evolve";
        assert_eq!(pgr_evo_parse(bad.as_ptr(), bad.len(), &mut out), 0);
        assert_eq!(out.token, 42);
        assert_eq!(pgr_evo_parse(std::ptr::null(), 0, &mut out), 0);
        assert_eq!(pgr_evo_parse(wire.as_ptr(), wire.len(), std::ptr::null_mut()), 0);
        assert_eq!(pgr_evo_valid_tag(std::ptr::null(), 0), 0);
    }

    #[test]
    fn ffi_normalize_and_budget() {
        let input = b"#Evolve";
        let mut buf = [0u8; 64];
        let mut written = 0usize;
        assert_eq!(
            pgr_evo_normalize_tag(input.as_ptr(), input.len(), buf.as_mut_ptr(), buf.len(), &mut written),
            1
        );
        assert_eq!(&buf[..written], b"evolve");
        // Too-small output buffer: rejected, nothing written.
        assert_eq!(
            pgr_evo_normalize_tag(input.as_ptr(), input.len(), buf.as_mut_ptr(), 3, &mut written),
            0
        );

        let budget = pgr_evo_budget_new();
        assert!(!budget.is_null());
        let candidate = PgrEvoCandidate {
            id: 1,
            species: 1,
            target: 2,
            form: 0,
            family: 10,
            candy: 12,
            item: 5,
            item_count: 1,
        };
        assert_eq!(pgr_evo_budget_reserve(budget, &candidate, 20, 2), 1);
        assert_eq!(pgr_evo_budget_reserve(budget, &candidate, 20, 2), 0, "second spend exceeds stock jointly");
        let mut found = 0u8;
        assert_eq!(pgr_evo_budget_candy_used(budget, 10, &mut found), 12);
        assert_eq!(found, 1);
        assert_eq!(pgr_evo_budget_item_used(budget, 5, std::ptr::null_mut()), 1);
        assert_eq!(pgr_evo_budget_item_used(budget, 99, &mut found), 0);
        assert_eq!(found, 0);
        pgr_evo_budget_free(budget);
        pgr_evo_budget_free(std::ptr::null_mut()); // no-op, must not crash
        assert_eq!(pgr_evo_budget_reserve(std::ptr::null_mut(), &candidate, 20, 2), 0);
    }
}
