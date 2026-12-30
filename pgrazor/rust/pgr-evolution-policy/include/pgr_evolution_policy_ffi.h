/* PGRazor batch-evolution policy FFI (Rust implementation).
 *
 * This header is the C view of pgrazor/rust/pgr-evolution-policy/src/lib.rs.
 * Layouts must stay byte-identical to the #[repr(C)] structs there; the
 * static asserts below fail the build if either side drifts.
 *
 * Booleans cross the boundary as uint8_t 0/1. All functions are pure with
 * respect to the game: they touch only caller buffers and their own budget
 * state, never game objects, so they are safe to call from any thread the
 * existing C++ policy was called from.
 */
#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* 80 bytes: token@0, mode@8, remove_tag@12, tag_len@13, tag@16. */
typedef struct PgrEvoCommand {
    int64_t token;
    int32_t mode;
    uint8_t remove_tag;
    uint8_t tag_len;
    uint8_t tag[64];
} PgrEvoCommand;

/* 40 bytes: id@0, species@8, target@12, form@16, family@20, candy@24,
 * item@28, item_count@32. Field order mirrors C++ pgr_evolution::Candidate. */
typedef struct PgrEvoCandidate {
    uint64_t id;
    int32_t species;
    int32_t target;
    int32_t form;
    int32_t family;
    int32_t candy;
    int32_t item;
    int32_t item_count;
} PgrEvoCandidate;

/* Opaque budget state owned by Rust; create/free through the functions below. */
typedef struct PgrEvoBudget PgrEvoBudget;

uint8_t pgr_evo_valid_tag(const uint8_t *data, size_t len);

/* Writes *out only on success. out == NULL yields 0. */
uint8_t pgr_evo_parse(const uint8_t *data, size_t len, PgrEvoCommand *out);

/* Normalized bytes are written to out[0..*out_len) with no NUL terminator.
 * Returns 0 (writing nothing) for invalid UTF-8 or out_cap too small.
 * out_len may be NULL. */
uint8_t pgr_evo_normalize_tag(const uint8_t *data, size_t len, uint8_t *out,
                              size_t out_cap, size_t *out_len);

uint8_t pgr_evo_reconciled_identity(uint64_t original_id, uint64_t result_id,
                                    int32_t target, uint8_t original_present,
                                    int32_t original_species,
                                    uint8_t result_present,
                                    int32_t result_species);

PgrEvoBudget *pgr_evo_budget_new(void);
void pgr_evo_budget_free(PgrEvoBudget *budget); /* NULL is a no-op */
uint8_t pgr_evo_budget_reserve(PgrEvoBudget *budget,
                               const PgrEvoCandidate *candidate,
                               int32_t candy_stock, int32_t item_stock);

/* *found (when non-NULL) receives 1 iff the key has any reservation. */
int64_t pgr_evo_budget_candy_used(const PgrEvoBudget *budget, int32_t family,
                                  uint8_t *found);
int64_t pgr_evo_budget_item_used(const PgrEvoBudget *budget, int32_t item,
                                 uint8_t *found);

#ifdef __cplusplus
} /* extern "C" */

static_assert(sizeof(PgrEvoCommand) == 80, "PgrEvoCommand size drifted from Rust");
static_assert(offsetof(PgrEvoCommand, tag) == 14, "PgrEvoCommand.tag offset drifted");
static_assert(sizeof(PgrEvoCandidate) == 40, "PgrEvoCandidate size drifted from Rust");
static_assert(offsetof(PgrEvoCandidate, species) == 8, "PgrEvoCandidate.species offset drifted");
static_assert(offsetof(PgrEvoCandidate, item_count) == 32, "PgrEvoCandidate.item_count offset drifted");
#else
_Static_assert(sizeof(PgrEvoCommand) == 80, "PgrEvoCommand size drifted from Rust");
_Static_assert(offsetof(PgrEvoCommand, tag) == 14, "PgrEvoCommand.tag offset drifted");
_Static_assert(sizeof(PgrEvoCandidate) == 40, "PgrEvoCandidate size drifted from Rust");
_Static_assert(offsetof(PgrEvoCandidate, species) == 8, "PgrEvoCandidate.species offset drifted");
_Static_assert(offsetof(PgrEvoCandidate, item_count) == 32, "PgrEvoCandidate.item_count offset drifted");
#endif
