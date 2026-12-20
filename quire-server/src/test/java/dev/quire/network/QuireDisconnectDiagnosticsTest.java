package dev.quire.network;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.handler.codec.DecoderException;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ServerboundKeepAlivePacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("Normal")
class QuireDisconnectDiagnosticsTest {

    @Test
    void formatsProtocolVersionLastPacketsKeepAliveAndRedactsIpv4() {
        QuireDisconnectDiagnostics diag = new QuireDisconnectDiagnostics();
        diag.recordOutbound(new ClientboundKeepAlivePacket(12345L));
        diag.recordOutbound(new ClientboundSystemChatPacket(Component.literal("hi"), false));
        diag.recordInbound(new ServerboundKeepAlivePacket(12345L));
        diag.recordFault("Compat777-C2S(id=57)", new DecoderException("Invalid tag from 203.0.113.42:51234"));

        String summary = diag.formatSummary(
            "TestPlayer",
            QuireProtocolCompat.PROTOCOL_26_3,
            "Timed out (peer 198.51.100.7:1234)",
            System.nanoTime()
        );

        assertTrue(summary.contains("player=TestPlayer"));
        assertTrue(summary.contains("proto=777(MC 26.3)"));
        assertTrue(summary.contains("rx=1 tx=2"));
        assertTrue(summary.contains("lastRecv=[keep_alive("));
        assertTrue(summary.contains("lastSent=[system_chat("));
        assertTrue(summary.contains("keep_alive("));
        assertTrue(summary.contains("Compat777-C2S(id=57)"));
        assertFalse(summary.contains("203.0.113.42"), "Fault must redact raw IPv4");
        assertFalse(summary.contains("198.51.100.7"), "Reason must redact raw IPv4");
    }

    @Test
    void formatsAllSupportedProtocolLabels() {
        assertTrue(QuireDisconnectDiagnostics.formatProtocol(777).equals("777(MC 26.3)"));
        assertTrue(QuireDisconnectDiagnostics.formatProtocol(778).equals("778(MC 26.4)"));
        assertTrue(QuireDisconnectDiagnostics.formatProtocol(779).equals("779(MC 26.4.1)"));
    }
}
