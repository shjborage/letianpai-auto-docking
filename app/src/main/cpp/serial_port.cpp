#include <jni.h>
#include <fcntl.h>
#include <termios.h>
#include <unistd.h>
#include <sys/select.h>
#include <cerrno>
#include <cstring>
#include <android/log.h>

#define LOG_TAG "LtpSerialJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static speed_t toSpeed(int baud) {
    switch (baud) {
        case 9600: return B9600;
        case 19200: return B19200;
        case 38400: return B38400;
        case 57600: return B57600;
        case 115200: return B115200;
        case 230400: return B230400;
        case 460800: return B460800;
        case 921600: return B921600;
        default: return B115200;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ltp_autodocking_SerialPortNative_openPort(
        JNIEnv *env, jobject /* thiz */, jstring pathStr, jint baudRate) {
    const char *path = env->GetStringUTFChars(pathStr, nullptr);
    int fd = open(path, O_RDWR | O_NOCTTY | O_NONBLOCK);
    if (fd < 0) {
        LOGE("open(%s) failed: %s", path, strerror(errno));
        env->ReleaseStringUTFChars(pathStr, path);
        return -1;
    }

    struct termios tty;
    memset(&tty, 0, sizeof(tty));
    if (tcgetattr(fd, &tty) != 0) {
        LOGE("tcgetattr failed: %s", strerror(errno));
        close(fd);
        env->ReleaseStringUTFChars(pathStr, path);
        return -2;
    }

    cfmakeraw(&tty);
    speed_t spd = toSpeed(baudRate);
    cfsetispeed(&tty, spd);
    cfsetospeed(&tty, spd);

    tty.c_cflag = (tty.c_cflag & ~CSIZE) | CS8;
    tty.c_cflag |= (CLOCAL | CREAD);
    tty.c_cflag &= ~(PARENB | PARODD | CSTOPB | CRTSCTS);
    tty.c_cc[VMIN] = 0;
    tty.c_cc[VTIME] = 1;

    tcflush(fd, TCIOFLUSH);
    if (tcsetattr(fd, TCSANOW, &tty) != 0) {
        LOGE("tcsetattr failed: %s", strerror(errno));
        close(fd);
        env->ReleaseStringUTFChars(pathStr, path);
        return -3;
    }

    LOGI("Opened %s at %d baud (fd=%d)", path, baudRate, fd);
    env->ReleaseStringUTFChars(pathStr, path);
    return fd;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ltp_autodocking_SerialPortNative_writeBytes(
        JNIEnv *env, jobject /* thiz */, jint fd, jbyteArray data) {
    if (fd < 0) return -1;
    jsize len = env->GetArrayLength(data);
    jbyte *buf = env->GetByteArrayElements(data, nullptr);
    ssize_t total = 0;
    while (total < len) {
        ssize_t n = write(fd, buf + total, static_cast<size_t>(len - total));
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN) {
                usleep(1000);
                continue;
            }
            LOGE("write failed: %s", strerror(errno));
            env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
            return -1;
        }
        total += n;
    }
    env->ReleaseByteArrayElements(data, buf, JNI_ABORT);
    return static_cast<jint>(total);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_ltp_autodocking_SerialPortNative_readBytes(
        JNIEnv *env, jobject /* thiz */, jint fd, jbyteArray outBuf, jint timeoutMs) {
    if (fd < 0) return -1;
    fd_set readfds;
    FD_ZERO(&readfds);
    FD_SET(fd, &readfds);

    struct timeval tv;
    tv.tv_sec = timeoutMs / 1000;
    tv.tv_usec = (timeoutMs % 1000) * 1000;

    int rv = select(fd + 1, &readfds, nullptr, nullptr, &tv);
    if (rv < 0) {
        if (errno == EINTR) return 0;
        return -1;
    }
    if (rv == 0) {
        return 0; // timeout
    }

    jsize cap = env->GetArrayLength(outBuf);
    jbyte *buf = env->GetByteArrayElements(outBuf, nullptr);
    ssize_t n = read(fd, buf, static_cast<size_t>(cap));
    env->ReleaseByteArrayElements(outBuf, buf, 0);
    if (n < 0) {
        if (errno == EAGAIN || errno == EINTR) return 0;
        return -1;
    }
    return static_cast<jint>(n);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ltp_autodocking_SerialPortNative_closePort(
        JNIEnv * /* env */, jobject /* thiz */, jint fd) {
    if (fd >= 0) {
        LOGI("Closing fd=%d", fd);
        close(fd);
    }
}
