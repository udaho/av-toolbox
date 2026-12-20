#include <errno.h>
#include <jni.h>
#include <sys/stat.h>

JNIEXPORT jint JNICALL
Java_com_humga_avtoolbox_ModificationTime_set(JNIEnv *env, jobject instance, jint fd, jlong millis)
{
    const struct timespec dates[2] = {
        {.tv_sec = 0, .tv_nsec = UTIME_OMIT},
        {.tv_sec = millis / 1000, .tv_nsec = (millis % 1000) * 1000000},
    };
    if (futimens(fd, dates) == 0)
    {
        return 0;
    }
    return errno;
}

JNIEXPORT jlong JNICALL
Java_com_humga_avtoolbox_ModificationTime_get(JNIEnv *env, jobject instance, jint fd)
{
    struct stat status;
    if (fstat(fd, &status) != 0)
    {
        return -1;
    }
    return (jlong) status.st_mtim.tv_sec * 1000 + status.st_mtim.tv_nsec / 1000000;
}
