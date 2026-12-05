    .text
    .align 4

    .extern ArtHookDispatchArm64

    .type art_hook_common_arm64, %function
art_hook_common_arm64:
    sub sp, sp, #160
    stp x29, x30, [sp, #0]
    mov x29, sp

    stp x0, x1, [sp, #16]
    stp x2, x3, [sp, #32]
    stp x4, x5, [sp, #48]
    stp x6, x7, [sp, #64]

    stp d0, d1, [sp, #80]
    stp d2, d3, [sp, #96]
    stp d4, d5, [sp, #112]
    stp d6, d7, [sp, #128]

    stp xzr, xzr, [sp, #144]

    mov w0, w9
    add x1, sp, #16
    add x2, sp, #80
    add x3, sp, #160
    add x4, sp, #144
    bl ArtHookDispatchArm64

    ldr x0, [sp, #144]
    ldr d0, [sp, #152]

    ldp x29, x30, [sp, #0]
    add sp, sp, #160
    ret
    .size art_hook_common_arm64, .-art_hook_common_arm64

    .macro ART_HOOK_SLOT id
    .global art_hook_slot_\id
    .hidden art_hook_slot_\id
    .type art_hook_slot_\id, %function
    .align 2
art_hook_slot_\id:
    mov w9, #\id
    b art_hook_common_arm64
    .size art_hook_slot_\id, .-art_hook_slot_\id
    .endm

    ART_HOOK_SLOT 0
    ART_HOOK_SLOT 1
    ART_HOOK_SLOT 2
    ART_HOOK_SLOT 3
    ART_HOOK_SLOT 4
    ART_HOOK_SLOT 5
    ART_HOOK_SLOT 6
    ART_HOOK_SLOT 7
    ART_HOOK_SLOT 8
    ART_HOOK_SLOT 9
    ART_HOOK_SLOT 10
    ART_HOOK_SLOT 11
    ART_HOOK_SLOT 12
    ART_HOOK_SLOT 13
    ART_HOOK_SLOT 14
    ART_HOOK_SLOT 15
    ART_HOOK_SLOT 16
    ART_HOOK_SLOT 17
    ART_HOOK_SLOT 18
    ART_HOOK_SLOT 19
    ART_HOOK_SLOT 20
    ART_HOOK_SLOT 21
    ART_HOOK_SLOT 22
    ART_HOOK_SLOT 23
    ART_HOOK_SLOT 24
    ART_HOOK_SLOT 25
    ART_HOOK_SLOT 26
    ART_HOOK_SLOT 27
    ART_HOOK_SLOT 28
    ART_HOOK_SLOT 29
    ART_HOOK_SLOT 30
    ART_HOOK_SLOT 31
    ART_HOOK_SLOT 32
    ART_HOOK_SLOT 33
    ART_HOOK_SLOT 34
    ART_HOOK_SLOT 35
    ART_HOOK_SLOT 36
    ART_HOOK_SLOT 37
    ART_HOOK_SLOT 38
    ART_HOOK_SLOT 39
    ART_HOOK_SLOT 40
    ART_HOOK_SLOT 41
    ART_HOOK_SLOT 42
    ART_HOOK_SLOT 43
    ART_HOOK_SLOT 44
    ART_HOOK_SLOT 45
    ART_HOOK_SLOT 46
    ART_HOOK_SLOT 47
    ART_HOOK_SLOT 48
    ART_HOOK_SLOT 49
    ART_HOOK_SLOT 50
    ART_HOOK_SLOT 51
    ART_HOOK_SLOT 52
    ART_HOOK_SLOT 53
    ART_HOOK_SLOT 54
    ART_HOOK_SLOT 55
    ART_HOOK_SLOT 56
    ART_HOOK_SLOT 57
    ART_HOOK_SLOT 58
    ART_HOOK_SLOT 59
    ART_HOOK_SLOT 60
    ART_HOOK_SLOT 61
    ART_HOOK_SLOT 62
    ART_HOOK_SLOT 63
