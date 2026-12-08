#include <dirent.h>
#include <errno.h>
#include <limits.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#if defined(__aarch64__)
#define HOST_AUDIT_ARCH AUDIT_ARCH_AARCH64
#elif defined(__x86_64__) && !defined(__ILP32__)
#define HOST_AUDIT_ARCH AUDIT_ARCH_X86_64
#else
#error Offline workspaces require arm64 or x86-64 userspace
#endif

#define DENY_CALL (SECCOMP_RET_ERRNO | EPERM)
#define DENY_SYSCALL(number) \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, number, 0, 1), \
    BPF_STMT(BPF_RET | BPF_K, DENY_CALL)

static int restrict_network(void) {
    struct sock_filter instructions[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, HOST_AUDIT_ARCH, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, DENY_CALL),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
#if defined(__x86_64__)
        // Ptrace uses -1 to skip a syscall. It is not an x32 syscall number.
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (unsigned int)-1, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP | BPF_JSET | BPF_K, 0x40000000, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, DENY_CALL),
#endif
        DENY_SYSCALL(__NR_connect),
        DENY_SYSCALL(__NR_bind),
        DENY_SYSCALL(__NR_listen),
        DENY_SYSCALL(__NR_accept),
        DENY_SYSCALL(__NR_accept4),
        DENY_SYSCALL(__NR_sendmsg),
#ifdef __NR_sendmmsg
        DENY_SYSCALL(__NR_sendmmsg),
#endif
        DENY_SYSCALL(__NR_io_uring_setup),
        DENY_SYSCALL(__NR_io_uring_enter),
        DENY_SYSCALL(__NR_io_uring_register),
        DENY_SYSCALL(__NR_pidfd_getfd),
        DENY_SYSCALL(__NR_bpf),
        // libc send() can use sendto() with a null destination on a local socketpair.
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_sendto, 0, 7),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[4])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, DENY_CALL),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[4]) + 4),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, DENY_CALL),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_socket, 1, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_socketpair, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_UNIX, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, DENY_CALL),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog filter = {
        .len = sizeof(instructions) / sizeof(instructions[0]),
        .filter = instructions,
    };
    if (prctl(PR_SET_NO_NEW_PRIVS, 1L, 0L, 0L, 0L) < 0) return -1;
    return prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &filter);
}

static int restrict_descriptors(void) {
    for (int fd = STDIN_FILENO; fd <= STDERR_FILENO; ++fd) {
        struct stat descriptor;
        if (fstat(fd, &descriptor) < 0) return -1;
        if (S_ISSOCK(descriptor.st_mode)) {
            errno = EPERM;
            return -1;
        }
    }

    // The wrapper is single-threaded. Closing inherited descriptors here blocks
    // access to sockets opened before the filter was installed.
    DIR *descriptors = opendir("/proc/self/fd");
    if (descriptors == NULL) return -1;
    int directory_fd = dirfd(descriptors);
    int error;
    for (;;) {
        errno = 0;
        struct dirent *entry = readdir(descriptors);
        if (entry == NULL) {
            error = errno;
            break;
        }
        char *end;
        long fd = strtol(entry->d_name, &end, 10);
        if (*end == '\0' && fd > STDERR_FILENO && fd <= INT_MAX && fd != directory_fd) {
            close((int)fd);
        }
    }
    closedir(descriptors);
    if (error == 0) return 0;
    errno = error;
    return -1;
}

int main(int argc, char **argv) {
    if (argc < 2 || argv[1][0] != '/') {
        fputs("CordiAct offline launcher requires an absolute executable path\n", stderr);
        return 125;
    }
    if (restrict_descriptors() < 0) {
        perror("CordiAct offline launcher could not clear inherited descriptors");
        return 125;
    }
    if (restrict_network() < 0) {
        perror("CordiAct offline launcher could not enforce the network policy");
        return 125;
    }
    execv(argv[1], argv + 1);
    perror("CordiAct offline launcher could not start the runtime");
    return 125;
}
