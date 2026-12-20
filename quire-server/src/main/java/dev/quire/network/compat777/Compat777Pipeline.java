package dev.quire.network.compat777;

import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelOutboundHandler;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.MinecraftServer;

/**
 * Factory creating isolated Netty handlers for Minecraft 26.3 (protocol 777) connections.
 *
 * <p>Called ONLY from {@link Connection#setupInboundProtocol} and
 * {@link Connection#setupOutboundProtocol} when {@code QuireProtocolCompat.isCompat26_3(protocolVersion)}
 * is true. Returns {@code null} for HANDSHAKING / STATUS / LOGIN (since {@code quire-gate}
 * owns 777 RSA login &amp; immediate compression).
 */
public final class Compat777Pipeline {
    private static volatile RegistryAccess cachedRegistryAccess;
    private static volatile Compat777IdMapProvider cachedCompatIds;

    private Compat777Pipeline() {
    }

    public static boolean shouldIntercept(final ConnectionProtocol protocol) {
        return protocol == ConnectionProtocol.CONFIGURATION || protocol == ConnectionProtocol.PLAY;
    }

    public static <T extends PacketListener> ChannelOutboundHandler createOutboundHandler(
        final Connection connection,
        final ProtocolInfo<T> nativeProtocol
    ) {
        if (!shouldIntercept(nativeProtocol.id())) {
            return null;
        }
        Compat777SessionState state = Compat777SessionState.getOrCreate(connection);
        RegistryAccess access = resolveRegistryAccess();
        Compat777IdMapProvider ids = resolveCompatIds(access);
        return new Compat777PacketEncoder<>(connection, nativeProtocol, state, access, ids);
    }

    public static <T extends PacketListener> ChannelInboundHandler createInboundHandler(
        final Connection connection,
        final ProtocolInfo<T> nativeProtocol,
        final T packetListener
    ) {
        if (!shouldIntercept(nativeProtocol.id())) {
            return null;
        }
        Compat777SessionState state = Compat777SessionState.getOrCreate(connection);
        RegistryAccess access = resolveRegistryAccess();
        Compat777IdMapProvider ids = resolveCompatIds(access);
        GameProtocols.Context gameCtx = (packetListener instanceof GameProtocols.Context ctx) ? ctx : null;
        return new Compat777PacketDecoder<>(connection, nativeProtocol, state, access, ids, gameCtx);
    }

    private static RegistryAccess resolveRegistryAccess() {
        MinecraftServer server = MinecraftServer.getServer();
        return server != null ? server.registryAccess() : null;
    }

    private static Compat777IdMapProvider resolveCompatIds(final RegistryAccess access) {
        if (access == null) {
            return null;
        }
        if (cachedRegistryAccess == access && cachedCompatIds != null) {
            return cachedCompatIds;
        }
        Compat777IdMapProvider created = new Compat777IdMapProvider(access);
        cachedRegistryAccess = access;
        cachedCompatIds = created;
        return created;
    }
}
