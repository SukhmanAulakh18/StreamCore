package io.github.sukhmanaulakh18.streamcore.engine.log;

/** When appended bytes are forced from the OS page cache to the storage device. */
public enum FlushPolicy {
    /**
     * {@code fsync} before an append returns. An acknowledged record survives a process crash
     * and an OS crash or power loss, as long as the device honours flush requests.
     */
    EVERY_APPEND,
    /**
     * Never fsync on append; the OS writes pages back on its own schedule, and {@link Log#flush()}
     * or {@link Log#close()} forces them. Acknowledged records survive a process crash
     * (the page cache outlives the process) but may be lost on an OS crash or power loss.
     */
    OS_PAGE_CACHE
}
