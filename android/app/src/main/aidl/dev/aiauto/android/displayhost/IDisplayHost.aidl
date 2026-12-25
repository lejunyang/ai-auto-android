package dev.aiauto.android.displayhost;

// 功能用途：定义 App 与 Shizuku 用户服务之间固定的三个方法；不接收路径、命令或文件，返回值为 DisplayHostReport 的 JSON。
interface IDisplayHost {
    // 交易码由 Shizuku 规定，服务被移除时调用。
    void destroy() = 16777114;
    String status() = 1;
    String start() = 2;
    String stop() = 3;
}
