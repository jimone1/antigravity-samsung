package com.antigravity.samsung.shizuku;

import android.os.ParcelFileDescriptor;

interface IShellUserService {
    void destroy() = 16777114;
    int getUid() = 1;
    String execJson(String command, String cwd, int timeoutSeconds) = 2;
    String installApkFromFd(in ParcelFileDescriptor apkFd, long apkSize, String expectedSha256, boolean allowDowngrade) = 3;
}
