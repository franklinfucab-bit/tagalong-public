// Hand-assembled from sen0325_i2s.pio, in the format pioasm writes.
// pioasm.exe is blocked on this laptop (Smart App Control), so it is not run here.
// Check: these 13 words appear byte-for-byte in the official v0.6-RX2 build
// (sen0325_setup-RAM.elf / .uf2), see tools/firmware/check_pio.py.
#pragma once

#if !PICO_NO_HARDWARE
#include "hardware/pio.h"
#endif

#define sen0325_i2s_wrap_target 1
#define sen0325_i2s_wrap 12
#define sen0325_i2s_pio_version 0

static const uint16_t sen0325_i2s_program_instructions[] = {
    0xe03d, //  0: set    x, 29           side 0
            //     .wrap_target
    0x4804, //  1: in     pins, 4         side 1
    0x0041, //  2: jmp    x--, 1          side 0
    0x4804, //  3: in     pins, 4         side 1
    0xf03d, //  4: set    x, 29           side 2
    0x5804, //  5: in     pins, 4         side 3
    0xb042, //  6: nop                    side 2
    0x5804, //  7: in     pins, 4         side 3
    0x1047, //  8: jmp    x--, 7          side 2
    0x5804, //  9: in     pins, 4         side 3
    0xe03d, // 10: set    x, 29           side 0
    0x4804, // 11: in     pins, 4         side 1
    0xa042, // 12: nop                    side 0
            //     .wrap
};

#if !PICO_NO_HARDWARE
static const struct pio_program sen0325_i2s_program = {
    .instructions = sen0325_i2s_program_instructions,
    .length = 13,
    .origin = -1,
    .pio_version = sen0325_i2s_pio_version,
#if PICO_PIO_VERSION > 0
    .used_gpio_ranges = 0x0
#endif
};

static inline pio_sm_config sen0325_i2s_program_get_default_config(uint offset) {
    pio_sm_config c = pio_get_default_sm_config();
    sm_config_set_wrap(&c, offset + sen0325_i2s_wrap_target, offset + sen0325_i2s_wrap);
    sm_config_set_sideset(&c, 2, false, false);
    return c;
}
#endif
