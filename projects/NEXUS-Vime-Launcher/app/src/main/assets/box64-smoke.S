/*
 * Minimal static x86_64 Linux ELF smoke test.
 * It uses only Linux write(2) and exit(2) syscalls, so it needs no x86_64
 * glibc or other guest libraries. It validates instruction translation and
 * the basic syscall bridge, not VimeWorld or GUI compatibility.
 */
.global _start
.section .text
_start:
    mov $1, %rax
    mov $1, %rdi
    lea message(%rip), %rsi
    mov $message_len, %rdx
    syscall

    mov $60, %rax
    xor %rdi, %rdi
    syscall

.section .rodata
message:
    .ascii "NEXUS_BOX64_X86_64_OK\n"
message_len = . - message

