package ph.opendtv.server;

import java.util.Arrays;

import ph.opendtv.ts.PacketSink;

public final class MultiplexRouterSelfTest {
    private static final class CountingSink implements PacketSink {
        int packets;
        int flushes;
        int firstByte = -1;

        @Override
        public void onPacket(byte[] buf, int off) {
            packets++;
            firstByte = buf[off] & 0xff;
        }

        @Override
        public void flush() {
            flushes++;
        }
    }

    public static void main(String[] args) {
        MultiplexPacketRouter router = new MultiplexPacketRouter();
        CountingSink first = new CountingSink();
        CountingSink second = new CountingSink();
        Object firstViewer = new Object();
        Object secondViewer = new Object();
        router.add(firstViewer, first);
        router.add(secondViewer, second);

        byte[] packet = new byte[188];
        Arrays.fill(packet, (byte) 0x47);
        router.onPacket(packet, 0);
        router.flush();
        check(first.packets == 1 && second.packets == 1, "one multiplex packet reaches both viewers");
        check(first.firstByte == 0x47 && second.firstByte == 0x47, "each viewer receives the packet bytes");
        check(first.flushes == 1 && second.flushes == 1, "flush is forwarded to both service filters");

        router.remove(firstViewer);
        router.onPacket(packet, 0);
        router.flush();
        check(first.packets == 1 && first.flushes == 1, "closed viewer is no longer routed packets");
        check(second.packets == 2 && second.flushes == 2, "remaining viewer keeps receiving the multiplex");
        router.remove(secondViewer);
        check(router.isEmpty(), "router becomes idle after its last viewer leaves");
        System.out.println("ALL MULTIPLEX ROUTER TESTS PASSED");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        System.out.println("ok: " + message);
    }
}
