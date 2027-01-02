package com.aresstack.hermes.speech;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * A lock between all programs on this computer: whoever holds it is the only one, in whichever process and however
 * often that process has loaded this library. The operating system frees it when its holder ends, in whatever way,
 * so a program that crashed never leaves one behind.
 */
final class MachineLock implements AutoCloseable {
    /**
     * One thread of this process at a time goes for a file: on systems other than Windows a process that closes a
     * file a second time open loses its locks on it.
     */
    private static final ConcurrentHashMap<Path, Semaphore> HERE = new ConcurrentHashMap<>();

    private final FileChannel channel;
    private final Semaphore here;

    private MachineLock(FileChannel channel, Semaphore here) {
        this.channel = channel;
        this.here = here;
    }

    /**
     * Waits for the lock.
     *
     * @param file     the file that stands for what is locked; it is created and stays empty
     * @param patience how long to wait for another holder
     * @return the lock, or null when it was not free within that time
     */
    static MachineLock take(Path file, Duration patience) throws IOException, InterruptedException {
        Path place = file.toAbsolutePath().normalize();
        long deadline = System.nanoTime() + patience.toNanos();
        Semaphore here = HERE.computeIfAbsent(place, any -> new Semaphore(1, true));
        if (!here.tryAcquire(patience.toNanos(), TimeUnit.NANOSECONDS)) return null;
        FileChannel channel = null;
        try {
            Files.createDirectories(place.getParent());
            channel = FileChannel.open(place, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            while (attempt(channel) == null) {
                if (System.nanoTime() >= deadline) {
                    channel.close();
                    here.release();
                    return null;
                }
                Thread.sleep(25);
            }
            return new MachineLock(channel, here);
        } catch (IOException | InterruptedException | RuntimeException failed) {
            if (channel != null) channel.close();
            here.release();
            throw failed;
        }
    }

    private static FileLock attempt(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException heldInThisProcess) {
            return null;
        }
    }

    @Override
    public void close() {
        try {
            // Closing the file frees the lock on it.
            channel.close();
        } catch (IOException closed) {
            // It is free then.
        } finally {
            here.release();
        }
    }
}
