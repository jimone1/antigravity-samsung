package com.antigravity.samsung.shizuku;

interface IShellUserService {
    void destroy() = 16777114;
    int getUid() = 1;
    String execJson(String command, String cwd, int timeoutSeconds) = 2;
}
