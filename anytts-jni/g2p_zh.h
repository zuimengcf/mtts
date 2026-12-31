#ifndef G2P_ZH_H
#define G2P_ZH_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Exact IDs 0..8 matching upstream engine/g2p.h */
#define ZH_PH_PAD   0
#define ZH_PH_SPACE 1
#define ZH_PH_EXCL  2
#define ZH_PH_QUOTE 3
#define ZH_PH_COMMA 4
#define ZH_PH_DOT   5
#define ZH_PH_COLON 6
#define ZH_PH_SEMI  7
#define ZH_PH_QUEST 8

#define ZH_VOCAB_SIZE 225

/* Convert UTF-8 Mandarin text to phoneme IDs [0 (BOS), ..., 0 (EOS)].
 * Pure C99, zero heap allocation. Returns count written or -1 on error. */
int zh_g2p_text_to_ids(const char *text, uint8_t *out_ids, int max_ids);

/* Flash table footprint in bytes. */
size_t zh_g2p_flash_bytes(void);

#ifdef __cplusplus
}
#endif

#endif /* G2P_ZH_H */
