package com.aresstack.hermes.speech;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;

import java.util.logging.Logger;

/**
 * Has the operating system itself end a process once the last program that holds on to it is gone, however that
 * program went: closed, crashed or ended in the task manager. Without it a model would stay in graphics memory
 * with nobody left to use it or to end it.
 *
 * <p>Windows does this with a job object: the process is put into a named job, every program that uses it opens
 * the job, and when the last handle of the job is closed (Windows closes those of a program that ends) the
 * processes in it end too.</p>
 */
interface ProcessGuard {
    /** Creates the guard with this name; null when the system has none to offer. */
    Hold create(String name);

    /** Holds on to the guard with this name as well; null when there is none (any more). */
    Hold open(String name);

    /** One program's hold; closing the last one ends the processes under the guard. */
    interface Hold extends AutoCloseable {
        /** Puts the process, and whatever it starts from now on, under the guard. */
        boolean take(long pid);

        @Override
        void close();
    }

    /** No guard: a process without users is then ended by the next program that looks. */
    ProcessGuard NONE = new ProcessGuard() {
        @Override
        public Hold create(String name) {
            return null;
        }

        @Override
        public Hold open(String name) {
            return null;
        }
    };

    /** The guard of the system this runs on. */
    static ProcessGuard ofThisSystem() {
        if (!System.getProperty("os.name", "").startsWith("Windows")) return NONE;
        try {
            return new WindowsJobs(Native.load("kernel32", WindowsJobs.Kernel.class));
        } catch (LinkageError | RuntimeException unavailable) {
            return NONE;
        }
    }

    /** Windows job objects. */
    final class WindowsJobs implements ProcessGuard {
        interface Kernel extends StdCallLibrary {
            Pointer CreateJobObjectW(Pointer security, WString name);

            Pointer OpenJobObjectW(int access, boolean inherit, WString name);

            boolean SetInformationJobObject(Pointer job, int kind, Pointer information, int size);

            boolean AssignProcessToJobObject(Pointer job, Pointer process);

            Pointer OpenProcess(int access, boolean inherit, int pid);

            boolean CloseHandle(Pointer handle);
        }

        private static final Logger LOG = Logger.getLogger(ProcessGuard.class.getName());
        private static final int JOB_OBJECT_QUERY = 0x0004;
        private static final int PROCESS_TERMINATE = 0x0001;
        private static final int PROCESS_SET_QUOTA = 0x0100;
        /** JobObjectExtendedLimitInformation: 144 bytes on 64-bit Windows, the limit flags at byte 16. */
        private static final int EXTENDED_LIMITS = 9;
        private static final int EXTENDED_LIMITS_SIZE = 144;
        private static final int LIMIT_FLAGS = 16;
        private static final int KILL_ON_JOB_CLOSE = 0x2000;

        private final Kernel kernel;

        WindowsJobs(Kernel kernel) {
            this.kernel = kernel;
        }

        private static WString named(String name) {
            return new WString("Local\\" + name);
        }

        @Override
        public Hold create(String name) {
            Pointer job = kernel.CreateJobObjectW(null, named(name));
            if (job == null) {
                LOG.warning("Kein Job-Objekt für " + name + " (Windows-Fehler " + Native.getLastError() + ")");
                return null;
            }
            try (Memory limits = new Memory(EXTENDED_LIMITS_SIZE)) {
                limits.clear();
                limits.setInt(LIMIT_FLAGS, KILL_ON_JOB_CLOSE);
                if (!kernel.SetInformationJobObject(job, EXTENDED_LIMITS, limits, EXTENDED_LIMITS_SIZE)) {
                    LOG.warning("Job-Objekt ohne Grenze (Windows-Fehler " + Native.getLastError() + ")");
                    kernel.CloseHandle(job);
                    return null;
                }
            }
            return new Job(job);
        }

        @Override
        public Hold open(String name) {
            Pointer job = kernel.OpenJobObjectW(JOB_OBJECT_QUERY, false, named(name));
            return job == null ? null : new Job(job);
        }

        private final class Job implements Hold {
            private Pointer job;

            Job(Pointer job) {
                this.job = job;
            }

            @Override
            public synchronized boolean take(long pid) {
                if (job == null) return false;
                Pointer process = kernel.OpenProcess(PROCESS_SET_QUOTA | PROCESS_TERMINATE, false, (int) pid);
                if (process == null) return false;
                try {
                    boolean taken = kernel.AssignProcessToJobObject(job, process);
                    if (!taken) LOG.warning("Prozess " + pid + " kam nicht unter das Job-Objekt (Windows-Fehler "
                            + Native.getLastError() + ")");
                    return taken;
                } finally {
                    kernel.CloseHandle(process);
                }
            }

            @Override
            public synchronized void close() {
                if (job == null) return;
                kernel.CloseHandle(job);
                job = null;
            }
        }
    }
}
