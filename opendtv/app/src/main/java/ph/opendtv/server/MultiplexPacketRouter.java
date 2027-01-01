package ph.opendtv.server;

import java.util.HashMap;
import java.util.Map;

import ph.opendtv.ts.PacketSink;

/** Fans one multiplex's packets out to the independent service filters for its viewers. */
final class MultiplexPacketRouter implements PacketSink {
    private final Map<Object, PacketSink> routes = new HashMap<>();

    synchronized void add(Object key, PacketSink sink) {
        routes.put(key, sink);
    }

    synchronized void remove(Object key) {
        routes.remove(key);
    }

    synchronized boolean isEmpty() {
        return routes.isEmpty();
    }

    @Override
    public synchronized void onPacket(byte[] buf, int off) {
        for (PacketSink sink : routes.values()) sink.onPacket(buf, off);
    }

    @Override
    public synchronized void flush() {
        for (PacketSink sink : routes.values()) sink.flush();
    }
}
