#ifndef BLACKBOX_ANTI_DETECTION_H
#define BLACKBOX_ANTI_DETECTION_H

class AntiDetection {
public:
    static void setHideRoot(bool enabled);
    static void setHideXposed(bool enabled);
    static bool isHideRoot();
    static bool isHideXposed();
    static bool isBlockedPath(const char *path);
};

#endif
