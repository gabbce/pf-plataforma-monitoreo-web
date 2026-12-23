package ar.edu.utn.frsf.pfc.station.auxiliary;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;

/** One owner across JVMs. Closing the channel (including on process exit) releases the lock. */
final class DeliveryLock implements AutoCloseable {

    // On POSIX, closing another descriptor for the same file can release a process lock.
    private static final Set<Path> HELD = new HashSet<>();
    private final Path path;
    private final FileChannel channel;

    private DeliveryLock(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    static synchronized DeliveryLock acquire(Path database) throws IOException {
        var file = database.toRealPath();
        var path = file.resolveSibling(file.getFileName() + ".delivery.lock");
        if (HELD.contains(path)) {
            throw new Busy();
        }
        var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() == null) {
                throw new Busy();
            }
            HELD.add(path);
            return new DeliveryLock(path, channel);
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    @Override
    public void close() throws IOException {
        synchronized (DeliveryLock.class) {
            channel.close();
            HELD.remove(path);
        }
    }

    static final class Busy extends IOException {
        Busy() {
            super("Record delivery already in progress for this Station database");
        }
    }
}
