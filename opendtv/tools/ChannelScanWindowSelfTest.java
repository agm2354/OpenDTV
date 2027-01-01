package ph.opendtv.server;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

import ph.opendtv.ts.Crc32Mpeg;
import ph.opendtv.ts.ServiceInfo;
import ph.opendtv.ts.TsDemux;

public final class ChannelScanWindowSelfTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static byte[] section(int tableId, int id, int... body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int length = 5 + body.length + 4;
        out.write(tableId);
        out.write(0xb0 | (length >> 8));
        out.write(length);
        out.write(id >> 8);
        out.write(id);
        out.write(0xc1);
        out.write(0);
        out.write(0);
        for (int value : body) out.write(value);
        byte[] data = out.toByteArray();
        int crc = Crc32Mpeg.calc(data, 0, data.length);
        out.write(crc >>> 24);
        out.write(crc >>> 16);
        out.write(crc >>> 8);
        out.write(crc);
        return out.toByteArray();
    }

    private static void feed(TsDemux demux, int pid, byte[] section) {
        byte[] packet = new byte[188];
        Arrays.fill(packet, (byte) 0xff);
        packet[0] = 0x47;
        packet[1] = (byte) (0x40 | (pid >> 8));
        packet[2] = (byte) pid;
        packet[3] = 0x10;
        packet[4] = 0;
        System.arraycopy(section, 0, packet, 5, section.length);
        demux.feed(packet, 0, packet.length);
    }

    public static void main(String[] args) {
        TsDemux demux = new TsDemux();
        ChannelScanWindow window = new ChannelScanWindow(1000);
        feed(demux, 0, section(0x00, 1,
                0, 1, 0xe1, 0, 0, 2, 0xe1, 1, 0, 3, 0xe1, 2));
        feed(demux, 0x100, section(0x02, 1,
                0xe2, 0, 0xf0, 0, 0x1b, 0xe2, 0, 0xf0, 0));
        check(window.services(demux).size() == 1, "first video service should be found");
        check(!window.isComplete(2500), "scan must not end when the first service arrives");

        feed(demux, 0x101, section(0x02, 2,
                0xe2, 1, 0xf0, 0, 0x1b, 0xe2, 1, 0xf0, 0));
        feed(demux, 0x102, section(0x02, 3,
                0xe2, 2, 0xf0, 0, 0x0f, 0xe2, 2, 0xf0, 0));
        check(!window.isComplete(10999), "scan must wait for the full observation window");
        check(window.isComplete(11000), "scan must finish at the deadline");
        List<ServiceInfo> services = window.services(demux);
        check(services.size() == 2 && services.get(0).serviceId == 1
                && services.get(1).serviceId == 2,
                "late video services must be included without adding audio-only services");
        System.out.println("ChannelScanWindowSelfTest passed");
    }
}
