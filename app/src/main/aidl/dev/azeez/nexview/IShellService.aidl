package dev.azeez.nexview;

interface IShellService {
    // Reserved transaction id expected by the Shizuku server.
    void destroy() = 16777114;

    // Runs a command in the shell-uid user service process.
    void exec(in String[] command) = 1;

    // Injects an actual mouse-wheel event targeted at an external display.
    boolean injectScroll(int displayId, int x, int y, float vertical, float horizontal) = 2;
}
