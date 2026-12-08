#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define MAX_IO_BYTES (64 * 1024)

static void throw_io(JNIEnv *env, const char *operation, int error) {
    if ((*env)->ExceptionCheck(env)) return;
    char message[128];
    snprintf(message, sizeof(message), "%s failed (errno %d)", operation, error);
    jclass type = (*env)->FindClass(env, "java/io/IOException");
    if (type != NULL) (*env)->ThrowNew(env, type, message);
}

static void free_vector(char **vector) {
    if (vector == NULL) return;
    for (char **value = vector; *value != NULL; ++value) free(*value);
    free(vector);
}

/* Arguments are standard UTF-8 bytes. JNI's modified UTF-8 would corrupt supplementary characters. */
static char **read_vector(JNIEnv *env, jobjectArray source) {
    jsize count = (*env)->GetArrayLength(env, source);
    char **vector = calloc((size_t)count + 1, sizeof(*vector));
    if (vector == NULL) {
        throw_io(env, "Allocate terminal arguments", ENOMEM);
        return NULL;
    }
    for (jsize i = 0; i < count; ++i) {
        jbyteArray bytes = (*env)->GetObjectArrayElement(env, source, i);
        if (bytes == NULL) {
            throw_io(env, "Read terminal argument", EINVAL);
            goto failure;
        }
        jsize length = (*env)->GetArrayLength(env, bytes);
        vector[i] = malloc((size_t)length + 1);
        if (vector[i] == NULL) {
            (*env)->DeleteLocalRef(env, bytes);
            throw_io(env, "Allocate terminal argument", ENOMEM);
            goto failure;
        }
        (*env)->GetByteArrayRegion(env, bytes, 0, length, (jbyte *)vector[i]);
        (*env)->DeleteLocalRef(env, bytes);
        if ((*env)->ExceptionCheck(env)) goto failure;
        if (memchr(vector[i], '\0', length) != NULL) {
            throw_io(env, "Read terminal argument", EINVAL);
            goto failure;
        }
        vector[i][length] = '\0';
    }
    return vector;

failure:
    free_vector(vector);
    return NULL;
}

/* The app is multithreaded. Keep the child on syscalls until execve. */
static void start_child(int slave, int notice, int fd_limit, pid_t parent,
                        const sigset_t *unblocked, char **argv, char **environment) {
    if (prctl(PR_SET_PDEATHSIG, SIGKILL) == -1) goto failure;
    if (getppid() != parent) _exit(127);
    const int signals[] = {SIGHUP, SIGINT, SIGQUIT, SIGPIPE, SIGTERM, SIGCHLD};
    struct sigaction disposition = {.sa_handler = SIG_DFL};
    if (sigemptyset(&disposition.sa_mask) == -1) goto failure;
    for (size_t i = 0; i < sizeof(signals) / sizeof(signals[0]); ++i) {
        if (sigaction(signals[i], &disposition, NULL) == -1) goto failure;
    }
    if (sigprocmask(SIG_SETMASK, unblocked, NULL) == -1 || setsid() == -1 ||
        ioctl(slave, TIOCSCTTY, 0) == -1) goto failure;
    for (int fd = STDIN_FILENO; fd <= STDERR_FILENO; ++fd) {
        if (dup2(slave, fd) == -1) goto failure;
    }
    for (int fd = STDERR_FILENO + 1; fd < fd_limit; ++fd) {
        if (fd != notice) close(fd);
    }
    execve(argv[0], argv, environment);

failure:
    {
        int error = errno;
        ssize_t count;
        do {
            count = write(notice, &error, sizeof(error));
        } while (count < 0 && errno == EINTR);
        _exit(127);
    }
}

JNIEXPORT jlong JNICALL Java_com_cordiact_app_linux_NativeLinuxPty_launch(
    JNIEnv *env, jobject instance, jobjectArray args, jobjectArray variables, jint columns, jint rows) {
    (void)instance;
    jlong result = -1;
    int master = -1;
    int slave = -1;
    int notice[2] = {-1, -1};
    char **argv = read_vector(env, args);
    if (argv == NULL) return result;
    char **environment = read_vector(env, variables);
    if (environment == NULL) goto cleanup;
    if (argv[0] == NULL || argv[0][0] != '/' || columns < 1 || columns > 500 || rows < 1 || rows > 500) {
        throw_io(env, "Validate terminal launch", EINVAL);
        goto cleanup;
    }

    master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC | O_NONBLOCK);
    if (master < 0 || grantpt(master) < 0 || unlockpt(master) < 0) goto failure;
    char name[128];
    int path_error = ptsname_r(master, name, sizeof(name));
    if (path_error != 0) {
        errno = path_error;
        goto failure;
    }
    slave = open(name, O_RDWR | O_NOCTTY | O_CLOEXEC | O_NOFOLLOW);
    struct winsize size = {.ws_row = (unsigned short)rows, .ws_col = (unsigned short)columns};
    if (slave < 0 || ioctl(slave, TIOCSWINSZ, &size) < 0 || pipe2(notice, O_CLOEXEC) < 0) goto failure;
    if (master <= STDERR_FILENO || slave <= STDERR_FILENO || notice[0] <= STDERR_FILENO ||
        notice[1] <= STDERR_FILENO) {
        errno = EBADF;
        goto failure;
    }

    struct rlimit limit;
    sigset_t unblocked;
    if (getrlimit(RLIMIT_NOFILE, &limit) < 0 || sigemptyset(&unblocked) < 0) goto failure;
    if (limit.rlim_max > INT_MAX) {
        errno = EINVAL;
        goto failure;
    }
    int fd_limit = (int)limit.rlim_max;
    pid_t parent = getpid();
    pid_t child = fork();
    if (child < 0) goto failure;
    if (child == 0) {
        close(notice[0]);
        start_child(slave, notice[1], fd_limit, parent, &unblocked, argv, environment);
        _exit(127);
    }
    close(notice[1]);
    notice[1] = -1;
    close(slave);
    slave = -1;

    int child_error = EIO;
    struct pollfd reader = {.fd = notice[0], .events = POLLIN};
    int ready;
    do {
        ready = poll(&reader, 1, 5000);
    } while (ready < 0 && errno == EINTR);
    if (ready == 0) errno = ETIMEDOUT;
    ssize_t count = -1;
    if (ready > 0) {
        do {
            count = read(notice[0], &child_error, sizeof(child_error));
        } while (count < 0 && errno == EINTR);
    }
    if (count != 0) {
        if (count != (ssize_t)sizeof(child_error)) {
            child_error = count < 0 ? errno : EIO;
            kill(child, SIGKILL);
        }
        while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {}
        errno = child_error;
        goto failure;
    }

    result = (jlong)(((uint64_t)(uint32_t)child << 32) | (uint32_t)master);
    master = -1;
    goto cleanup;

failure:
    throw_io(env, "Start Linux terminal", errno);
cleanup:
    if (master >= 0) close(master);
    if (slave >= 0) close(slave);
    if (notice[0] >= 0) close(notice[0]);
    if (notice[1] >= 0) close(notice[1]);
    free_vector(argv);
    free_vector(environment);
    return result;
}

JNIEXPORT jbyteArray JNICALL Java_com_cordiact_app_linux_NativeLinuxPty_read(
    JNIEnv *env, jobject instance, jint master, jint bound) {
    (void)instance;
    if (bound < 1 || bound > MAX_IO_BYTES) {
        throw_io(env, "Read Linux terminal", EINVAL);
        return NULL;
    }
    jbyte bytes[MAX_IO_BYTES];
    ssize_t count;
    do {
        count = read(master, bytes, (size_t)bound);
    } while (count < 0 && errno == EINTR);
    if (count < 0 && (errno == EAGAIN || errno == EIO)) count = 0;
    if (count < 0) {
        throw_io(env, "Read Linux terminal", errno);
        return NULL;
    }
    jbyteArray output = (*env)->NewByteArray(env, (jsize)count);
    if (output != NULL && count != 0) (*env)->SetByteArrayRegion(env, output, 0, (jsize)count, bytes);
    return output;
}

JNIEXPORT jint JNICALL Java_com_cordiact_app_linux_NativeLinuxPty_write(
    JNIEnv *env, jobject instance, jint master, jbyteArray input) {
    (void)instance;
    jsize length = (*env)->GetArrayLength(env, input);
    if (length > MAX_IO_BYTES) {
        throw_io(env, "Write Linux terminal", EINVAL);
        return -1;
    }
    jbyte bytes[MAX_IO_BYTES];
    (*env)->GetByteArrayRegion(env, input, 0, length, bytes);
    if ((*env)->ExceptionCheck(env)) return -1;
    ssize_t count;
    do {
        count = write(master, bytes, (size_t)length);
    } while (count < 0 && errno == EINTR);
    if (count < 0 && errno == EAGAIN) return 0;
    if (count < 0) throw_io(env, "Write Linux terminal", errno);
    return (jint)count;
}

JNIEXPORT void JNICALL Java_com_cordiact_app_linux_NativeLinuxPty_resize(
    JNIEnv *env, jobject instance, jint master, jint columns, jint rows) {
    (void)instance;
    struct winsize size = {.ws_row = (unsigned short)rows, .ws_col = (unsigned short)columns};
    if (ioctl(master, TIOCSWINSZ, &size) < 0) throw_io(env, "Resize Linux terminal", errno);
}

JNIEXPORT jint JNICALL Java_com_cordiact_app_linux_NativeLinuxPty_pollExit(
    JNIEnv *env, jobject instance, jint child) {
    (void)instance;
    int status;
    pid_t result;
    do {
        result = waitpid(child, &status, WNOHANG);
    } while (result < 0 && errno == EINTR);
    if (result < 0) {
        if (errno == ECHILD) return -2;
        throw_io(env, "Observe Linux terminal exit", errno);
        return -2;
    }
    if (result == 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 256 + WTERMSIG(status);
    return -1;
}

JNIEXPORT jboolean JNICALL Java_com_cordiact_app_linux_NativeLinuxPty_signal(
    JNIEnv *env, jobject instance, jint child, jint signal_number) {
    (void)instance;
    if (kill(-child, signal_number) == 0) return JNI_TRUE;
    if (errno != ESRCH) throw_io(env, "Signal Linux terminal process group", errno);
    return JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_cordiact_app_linux_NativeLinuxPty_close(
    JNIEnv *env, jobject instance, jint master) {
    (void)env;
    (void)instance;
    close(master);
}
