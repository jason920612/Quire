package dev.quire.network;

import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import java.util.Locale;
import java.util.regex.Pattern;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.slf4j.Logger;

/**
 * Lightweight, zero-IP, per-connection packet ring buffer that logs the exact client
 * Minecraft version (26.3 / 26.4 / 26.4.1), last KeepAlive timestamps, last received (C2S)
 * and last sent (S2C) packets, and any codec/Netty fault whenever a player joins or disconnects.
 */
public final class QuireDisconnectDiagnostics {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int RING_SIZE = 6;
    private static final Pattern RAW_IPV4_PATTERN =
        Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d{1,5})?\\b");

    private final long createdNanos = System.nanoTime();

    private final PacketType<?>[] recvTypes = new PacketType<?>[RING_SIZE];
    private final long[] recvNanos = new long[RING_SIZE];
    private int recvCursor = 0;
    private long recvTotal = 0L;

    private final PacketType<?>[] sentTypes = new PacketType<?>[RING_SIZE];
    private final long[] sentNanos = new long[RING_SIZE];
    private int sentCursor = 0;
    private long sentTotal = 0L;

    private volatile long lastKeepAliveSentNanos = 0L;
    private volatile long lastKeepAliveRecvNanos = 0L;
    private volatile String lastPhase = "HANDSHAKING";
    private volatile String lastFault = null;
    private volatile long lastFaultNanos = 0L;
    private volatile boolean joinLogged = false;

    public void onEnterPhase(
        final Connection connection,
        final ConnectionProtocol protocol,
        final PacketListener listener
    ) {
        if (protocol != null) {
            this.lastPhase = protocol.name();
        }
        if (protocol == ConnectionProtocol.PLAY && !this.joinLogged && listener instanceof ServerGamePacketListenerImpl game) {
            this.joinLogged = true;
            GameProfile owner = game.getOwner();
            String playerName = owner != null && owner.name() != null ? owner.name() : "<unknown>";
            LOGGER.info(
                "[QuireConn] JOIN player={} proto={} phase=PLAY",
                playerName,
                formatProtocol(connection != null ? connection.protocolVersion : 0)
            );
        }
    }

    public void recordInbound(final Packet<?> packet) {
        if (packet == null) {
            return;
        }
        long now = System.nanoTime();
        PacketType<?> type = packet.type();
        synchronized (this.recvTypes) {
            this.recvTypes[this.recvCursor] = type;
            this.recvNanos[this.recvCursor] = now;
            this.recvCursor = (this.recvCursor + 1) % RING_SIZE;
            this.recvTotal++;
        }
        if (packet instanceof ServerboundKeepAlivePacket) {
            this.lastKeepAliveRecvNanos = now;
        }
    }

    public void recordOutbound(final Packet<?> packet) {
        if (packet == null) {
            return;
        }
        long now = System.nanoTime();
        PacketType<?> type = packet.type();
        synchronized (this.sentTypes) {
            this.sentTypes[this.sentCursor] = type;
            this.sentNanos[this.sentCursor] = now;
            this.sentCursor = (this.sentCursor + 1) % RING_SIZE;
            this.sentTotal++;
        }
        if (packet instanceof ClientboundKeepAlivePacket) {
            this.lastKeepAliveSentNanos = now;
        }
    }

    public void recordFault(final String stage, final Throwable cause) {
        if (cause == null) {
            return;
        }
        this.lastFaultNanos = System.nanoTime();
        this.lastFault = sanitizeText(stage + ":" + summarizeThrowable(cause), 220);
    }

    public void logDisconnect(
        final Connection connection,
        final PacketListener listener,
        final DisconnectionDetails details
    ) {
        String playerName = resolvePlayerName(listener);
        if (playerName == null) {
            return; // Ignore anonymous SLP pings / port scanners without a player identity
        }
        int proto = connection != null ? connection.protocolVersion : 0;
        String reason = details != null && details.reason() != null
            ? sanitizeText(details.reason().getString(), 180)
            : "unknown";
        String summary = formatSummary(playerName, proto, reason, System.nanoTime());
        LOGGER.info("{}", summary);
    }

    public String formatSummary(
        final String playerName,
        final int protocolVersion,
        final String reason,
        final long nowNanos
    ) {
        double aliveSec = Math.max(0.0, (nowNanos - this.createdNanos) / 1_000_000_000.0);
        String kaSent = this.lastKeepAliveSentNanos == 0L
            ? "never"
            : "-" + Math.max(0L, (nowNanos - this.lastKeepAliveSentNanos) / 1_000_000L) + "ms";
        String kaRecv = this.lastKeepAliveRecvNanos == 0L
            ? "never"
            : "-" + Math.max(0L, (nowNanos - this.lastKeepAliveRecvNanos) / 1_000_000L) + "ms";

        String faultPart;
        if (this.lastFault == null) {
            faultPart = "none";
        } else {
            long faultAgeMs = Math.max(0L, (nowNanos - this.lastFaultNanos) / 1_000_000L);
            faultPart = this.lastFault + " (-" + faultAgeMs + "ms)";
        }

        String lastRecv;
        long rx;
        synchronized (this.recvTypes) {
            rx = this.recvTotal;
            lastRecv = formatRing(this.recvTypes, this.recvNanos, this.recvCursor, nowNanos);
        }

        String lastSent;
        long tx;
        synchronized (this.sentTypes) {
            tx = this.sentTotal;
            lastSent = formatRing(this.sentTypes, this.sentNanos, this.sentCursor, nowNanos);
        }

        return String.format(
            Locale.ROOT,
            "[QuireConn] DISCONNECT player=%s proto=%s phase=%s alive=%.1fs rx=%d tx=%d reason=\"%s\" fault=%s keepAlive(s2c=%s,c2s=%s) lastRecv=[%s] lastSent=[%s]",
            playerName,
            formatProtocol(protocolVersion),
            this.lastPhase,
            aliveSec,
            rx,
            tx,
            sanitizeText(reason, 180),
            faultPart,
            kaSent,
            kaRecv,
            lastRecv,
            lastSent
        );
    }

    public static String formatProtocol(final int protocolVersion) {
        return switch (protocolVersion) {
            case QuireProtocolCompat.PROTOCOL_26_3 -> "777(MC 26.3)";
            case QuireProtocolCompat.PROTOCOL_26_4 -> "778(MC 26.4)";
            case QuireProtocolCompat.PROTOCOL_26_4_1 -> "779(MC 26.4.1)";
            default -> protocolVersion + "(other)";
        };
    }

    private static String resolvePlayerName(final PacketListener listener) {
        if (listener instanceof ServerCommonPacketListenerImpl common) {
            GameProfile owner = common.getOwner();
            return owner != null && owner.name() != null ? owner.name() : "<unknown>";
        }
        if (listener instanceof ServerLoginPacketListenerImpl login) {
            GameProfile profile = login.resolvedUserProfile;
            if (profile != null && profile.name() != null) {
                return profile.name();
            }
            if (login.requestedUsername != null && !login.requestedUsername.isEmpty()) {
                return login.requestedUsername;
            }
        }
        return null;
    }

    private static String formatRing(
        final PacketType<?>[] types,
        final long[] nanos,
        final int cursor,
        final long nowNanos
    ) {
        StringBuilder sb = new StringBuilder(128);
        boolean first = true;
        // Newest first so the most recent triggering packet appears immediately at index 0
        for (int offset = 1; offset <= RING_SIZE; offset++) {
            int idx = (cursor - offset + RING_SIZE) % RING_SIZE;
            PacketType<?> type = types[idx];
            if (type == null) {
                continue;
            }
            if (!first) {
                sb.append(", ");
            }
            first = false;
            long ageMs = Math.max(0L, (nowNanos - nanos[idx]) / 1_000_000L);
            sb.append(type.id().getPath()).append("(-").append(ageMs).append("ms)");
        }
        return sb.toString();
    }

    private static String summarizeThrowable(final Throwable cause) {
        Throwable root = cause;
        int depth = 0;
        while (root.getCause() != null && root.getCause() != root && depth < 6) {
            root = root.getCause();
            depth++;
        }
        String top = cause.getClass().getSimpleName() + (cause.getMessage() != null ? "(" + cause.getMessage() + ")" : "");
        if (root != cause) {
            String leaf = root.getClass().getSimpleName() + (root.getMessage() != null ? "(" + root.getMessage() + ")" : "");
            return top + " -> " + leaf;
        }
        return top;
    }

    public static String sanitizeText(final String input, final int maxLen) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String clean = RAW_IPV4_PATTERN.matcher(input).replaceAll("<redacted>");
        clean = clean.replace('\r', ' ').replace('\n', ' ').replace('"', '\'').trim();
        if (clean.length() > maxLen) {
            return clean.substring(0, maxLen) + "...";
        }
        return clean;
    }
}
