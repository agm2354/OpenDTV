package ph.opendtv.server;

import java.util.ArrayList;
import java.util.List;

import ph.opendtv.ts.ServiceInfo;
import ph.opendtv.ts.TsDemux;

/** Collects services over a complete observation window for one multiplex. */
final class ChannelScanWindow {
    private static final long DURATION_MS = 10_000;
    private final long startedAt;

    ChannelScanWindow(long startedAt) {
        this.startedAt = startedAt;
    }

    boolean isComplete(long now) {
        return now - startedAt >= DURATION_MS;
    }

    List<ServiceInfo> services(TsDemux demux) {
        List<ServiceInfo> result = new ArrayList<>();
        for (ServiceInfo service : demux.getServices()) {
            if (service.pmtSeen && !service.streams.isEmpty() && service.hasVideo()) {
                result.add(service);
            }
        }
        return result;
    }
}
