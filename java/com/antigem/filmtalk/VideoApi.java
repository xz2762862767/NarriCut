package com.antigem.filmtalk;

/**
 * 兼容旧代码的占位类：本版本已移除所有云端大模型 / 云端 TTS 调用，
 * 仅保留任务取消异常，整个 App 不申请联网权限。
 */
public final class VideoApi {
    private VideoApi() {}

    public static class CancelledException extends Exception {
        public CancelledException() { super("cancelled"); }
    }

    public static class ApiException extends Exception {
        public int httpStatus = 0;
        public ApiException(String m) { super(m); }
    }
}
