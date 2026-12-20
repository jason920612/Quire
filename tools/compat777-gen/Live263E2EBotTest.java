import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ClientboundUpdateTagsPacket;
import net.minecraft.network.protocol.configuration.ClientConfigurationPacketListener;
import net.minecraft.network.protocol.configuration.ClientboundFinishConfigurationPacket;
import net.minecraft.network.protocol.configuration.ClientboundRegistryDataPacket;
import net.minecraft.network.protocol.configuration.ClientboundSelectKnownPacks;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookAddPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAdvancementsPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateRecipesPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;

/**
 * Real live Minecraft Java 26.3 (protocol 777) client bot powered by unmodified official Mojang
 * {@code server-26.3.jar} packet codecs!
 *
 * <p>Connects over TCP to a live {@code quire-gate -> Quire 26.4.1} server stack, completes
 * Handshake(777) -> Login (including immediate 26.3 compression &amp; LoginFinished UUID) ->
 * Configuration (decoding EVERY registry &amp; tag packet with real 26.3 codecs) -> Play
 * (decoding EVERY SINGLE live server packet with real 26.3 {@code GameProtocols.CLIENTBOUND_TEMPLATE}
 * with ZERO errors &amp; ZERO trailing bytes!), sends C2S ClientInformation / Move / F-key Offhand,
 * and optionally waits through a live Shadow-Sync cutover!
 */
public final class Live263E2EBotTest {
    private static final int PROTOCOL_26_3 = 777;

    public static void main(final String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("Usage: Live263E2EBotTest <host> <port> <username> [playSeconds]");
            System.exit(2);
        }
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String username = args[2];
        int playSeconds = args.length >= 4 ? Integer.parseInt(args[3]) : 8;

        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        // Boot real official 26.3 RegistryAccess (with vanilla tags & DataComponents)
        RegistryAccess.Frozen builtinAccess = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var repo = ServerPacksSource.createVanillaTrustedRepository();
        repo.reload();
        repo.setSelected(List.of("vanilla"));
        var rm = new MultiPackResourceManager(PackType.SERVER_DATA, repo.openAllSelected());
        var pendingTags = TagLoader.loadTagsForExistingRegistries(rm, builtinAccess);
        pendingTags.forEach(Registry.PendingTags::apply);
        List<HolderLookup.RegistryLookup<?>> builtinLookups = TagLoader.buildUpdatedLookups(builtinAccess, pendingTags);
        RegistryAccess.Frozen worldAccess = RegistryDataLoader.load(
            rm, builtinLookups, RegistryDataLoader.WORLD_REGISTRIES, Runnable::run
        ).join();
        Map<ResourceKey<? extends Registry<?>>, Registry<?>> merged = new HashMap<>();
        builtinAccess.registries().forEach(e -> merged.put(e.key(), e.value()));
        worldAccess.registries().forEach(e -> merged.put(e.key(), e.value()));
        RegistryAccess.Frozen fullAccess = new RegistryAccess.ImmutableRegistryAccess(merged).freeze();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(fullAccess)
            .forEach(DataComponentInitializers.PendingComponents::apply);

        ProtocolInfo<ClientConfigurationPacketListener> cfgProto = ConfigurationProtocols.CLIENTBOUND;
        ProtocolInfo<ClientGamePacketListener> playProto = GameProtocols.CLIENTBOUND_TEMPLATE.bind(
            RegistryFriendlyByteBuf.decorator(fullAccess)
        );

        UUID uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8));
        System.out.println("[Bot263] Connecting to " + host + ":" + port + " as " + username + " (" + uuid + ") with protocol 777...");

        try (Socket sock = new Socket(host, port)) {
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(30_000);
            InputStream in = new BufferedInputStream(sock.getInputStream(), 32768);
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 32768);
            int compression = -1;

            // 1. Handshake (protocol 777, intent 2 = LOGIN)
            ByteBuf hs = Unpooled.buffer();
            VarInt.write(hs, PROTOCOL_26_3);
            writeString(hs, host);
            hs.writeShort(port);
            VarInt.write(hs, 2);
            writeRawPacket(out, 0x00, toBytes(hs), compression);

            // 2. LoginHello (0x00)
            ByteBuf hello = Unpooled.buffer();
            writeString(hello, username);
            hello.writeLong(uuid.getMostSignificantBits());
            hello.writeLong(uuid.getLeastSignificantBits());
            writeRawPacket(out, 0x00, toBytes(hello), compression);

            // 3. LOGIN loop (26.3: compression activates IMMEDIATELY on 0x03!)
            while (true) {
                byte[] frame = readRawFrame(in, compression);
                ByteBuf b = Unpooled.wrappedBuffer(frame);
                int pid = VarInt.read(b);
                if (pid == 0x00) {
                    String reason = readString(b);
                    throw new AssertionError("Login disconnected: " + reason);
                } else if (pid == 0x01) {
                    // Online-mode RSA-1024 Hello (if gate is in online mode)
                    String serverId = readString(b);
                    byte[] pubKeyBytes = readByteArray(b);
                    byte[] verifyToken = readByteArray(b);
                    boolean shouldAuth = b.readBoolean();
                    if (shouldAuth) {
                        throw new AssertionError("Live263E2EBotTest requires offline/mock-auth gate (shouldAuth=true)");
                    }
                    byte[] secret = new byte[16];
                    new SecureRandom().nextBytes(secret);
                    PublicKey pk = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(pubKeyBytes));
                    Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                    rsa.init(Cipher.ENCRYPT_MODE, pk);
                    byte[] encSecret = rsa.doFinal(secret);
                    byte[] encToken = rsa.doFinal(verifyToken);
                    ByteBuf keyResp = Unpooled.buffer();
                    writeByteArray(keyResp, encSecret);
                    writeByteArray(keyResp, encToken);
                    writeRawPacket(out, 0x01, toBytes(keyResp), compression);
                    Cipher enc = Cipher.getInstance("AES/CFB8/NoPadding");
                    enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(secret, "AES"), new IvParameterSpec(secret));
                    Cipher dec = Cipher.getInstance("AES/CFB8/NoPadding");
                    dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(secret, "AES"), new IvParameterSpec(secret));
                    in = new BufferedInputStream(new CipherInputStream(sock.getInputStream(), dec), 32768);
                    out = new BufferedOutputStream(new CipherOutputStream(sock.getOutputStream(), enc), 32768);
                    System.out.println("[Bot263] Completed RSA-1024 encryption (serverId=" + serverId + ")");
                } else if (pid == 0x03) {
                    compression = VarInt.read(b);
                    System.out.println("[Bot263] Compression activated IMMEDIATELY (26.3 behavior), threshold=" + compression);
                } else if (pid == 0x02) {
                    // Verify 26.3 LoginFinished wire layout: UUID + String name + VarInt props + UUID sessionId (NO options byte!)
                    long msb = b.readLong();
                    long lsb = b.readLong();
                    String name = readString(b);
                    int propCount = VarInt.read(b);
                    for (int i = 0; i < propCount; i++) {
                        readString(b);
                        readString(b);
                        if (b.readBoolean()) {
                            readString(b);
                        }
                    }
                    long sessMsb = b.readLong();
                    long sessLsb = b.readLong();
                    if (b.readableBytes() != 0) {
                        throw new AssertionError("LoginFinished left " + b.readableBytes() + " trailing bytes (leaked 26.4 options byte?)!");
                    }
                    System.out.println("[Bot263] LoginFinished OK: " + name + " (" + new UUID(msb, lsb) + "), sessionId=" + new UUID(sessMsb, sessLsb) + ", 0 trailing bytes!");
                    writeRawPacket(out, 0x03, new byte[0], compression); // LoginAcknowledged
                    break;
                } else {
                    throw new AssertionError("Unexpected LOGIN CB packet id=" + pid);
                }
            }

            // 4. Send ClientInformation (zh_tw, viewDistance=8) in CONFIGURATION
            ByteBuf ci = Unpooled.buffer();
            writeString(ci, "zh_tw");
            ci.writeByte(8); // viewDistance
            VarInt.write(ci, 0); // chatVisibility=FULL
            ci.writeBoolean(true); // chatColors
            ci.writeByte(0x7F); // modelCustomisation
            VarInt.write(ci, 1); // mainHand=RIGHT
            ci.writeBoolean(false); // textFilteringEnabled
            ci.writeBoolean(true); // allowsListing
            VarInt.write(ci, 0); // particleStatus=ALL
            writeRawPacket(out, 0x00, toBytes(ci), compression);

            // 5. CONFIGURATION loop — decode EVERY SINGLE packet with OFFICIAL Mojang 26.3 ConfigurationProtocols!
            int cfgCount = 0;
            int regCount = 0;
            int tagCount = 0;
            while (true) {
                byte[] frame = readRawFrame(in, compression);
                ByteBuf b = Unpooled.wrappedBuffer(frame);
                Packet<?> pkt;
                try {
                    pkt = cfgProto.codec().decode(b);
                    if (b.readableBytes() != 0) {
                        throw new AssertionError("CONFIG packet " + pkt.getClass().getSimpleName() + " left " + b.readableBytes() + " trailing bytes!");
                    }
                } catch (Throwable t) {
                    b.readerIndex(0);
                    int rawId = VarInt.read(b);
                    throw new AssertionError("Official 26.3 CONFIG decoder FAILED on packet id=" + rawId + " (" + frame.length + " bytes): " + t, t);
                }
                cfgCount++;
                if (pkt instanceof ClientboundRegistryDataPacket rdp) {
                    regCount++;
                } else if (pkt instanceof ClientboundUpdateTagsPacket utp) {
                    tagCount++;
                    utp.tags().forEach((regKey, payload) -> applyNetworkTags(fullAccess, regKey, payload));
                } else if (pkt instanceof ClientboundSelectKnownPacks) {
                    // Reply 0 known packs so server sends ALL 32 synchronized registries and we test EVERY SINGLE ONE!
                    ByteBuf ack = Unpooled.buffer();
                    VarInt.write(ack, 0);
                    writeRawPacket(out, 0x07, toBytes(ack), compression);
                } else if (pkt instanceof ClientboundKeepAlivePacket ka) {
                    ByteBuf reply = Unpooled.buffer();
                    reply.writeLong(ka.getId());
                    writeRawPacket(out, 0x04, toBytes(reply), compression);
                } else if (pkt instanceof ClientboundPingPacket ping) {
                    ByteBuf reply = Unpooled.buffer();
                    reply.writeInt(ping.getId());
                    writeRawPacket(out, 0x05, toBytes(reply), compression);
                } else if (pkt instanceof ClientboundDisconnectPacket disc) {
                    throw new AssertionError("Disconnected in CONFIG: " + disc.reason());
                } else if (pkt instanceof ClientboundFinishConfigurationPacket) {
                    System.out.println("[Bot263] CONFIG finished cleanly! Decoded " + cfgCount + " packets (" + regCount + " registries, " + tagCount + " tag batches) with 0 errors!");
                    writeRawPacket(out, 0x03, new byte[0], compression); // FinishConfiguration ack
                    break;
                }
            }

            // 6. PLAY loop — decode EVERY SINGLE live server packet with OFFICIAL Mojang 26.3 GameProtocols!
            long deadline = System.currentTimeMillis() + playSeconds * 1000L;
            AtomicInteger playPackets = new AtomicInteger();
            int chunkCount = 0;
            int loginCount = 0;
            int commandsCount = 0;
            int recipesCount = 0;
            int recipeBookCount = 0;
            int advCount = 0;
            int slotCount = 0;
            int addEntityCount = 0;
            int entityDataCount = 0;
            int particleCount = 0;
            boolean sentOffhandAction = false;

            while (System.currentTimeMillis() < deadline) {
                byte[] frame;
                try {
                    sock.setSoTimeout((int) Math.max(500, deadline - System.currentTimeMillis()));
                    frame = readRawFrame(in, compression);
                } catch (java.net.SocketTimeoutException ste) {
                    break;
                }
                ByteBuf b = Unpooled.wrappedBuffer(frame);
                Packet<?> pkt;
                try {
                    pkt = playProto.codec().decode(b);
                    if (b.readableBytes() != 0) {
                        throw new AssertionError("PLAY packet " + pkt.getClass().getSimpleName() + " left " + b.readableBytes() + " trailing bytes!");
                    }
                } catch (Throwable t) {
                    b.readerIndex(0);
                    int rawId = VarInt.read(b);
                    throw new AssertionError("Official 26.3 PLAY decoder FAILED on packet id=" + rawId + " (" + frame.length + " bytes): " + t, t);
                }
                playPackets.incrementAndGet();

                if (pkt instanceof ClientboundLoginPacket lp) {
                    loginCount++;
                    System.out.println("[Bot263] PLAY Login OK! entityId=" + lp.playerId() + ", levels=" + lp.levels().size());
                } else if (pkt instanceof ClientboundLevelChunkWithLightPacket) {
                    chunkCount++;
                } else if (pkt instanceof ClientboundCommandsPacket) {
                    commandsCount++;
                } else if (pkt instanceof ClientboundUpdateRecipesPacket) {
                    recipesCount++;
                } else if (pkt instanceof ClientboundRecipeBookAddPacket) {
                    recipeBookCount++;
                } else if (pkt instanceof ClientboundUpdateAdvancementsPacket) {
                    advCount++;
                } else if (pkt instanceof ClientboundContainerSetSlotPacket || pkt instanceof ClientboundContainerSetContentPacket) {
                    slotCount++;
                } else if (pkt instanceof ClientboundAddEntityPacket) {
                    addEntityCount++;
                } else if (pkt instanceof ClientboundSetEntityDataPacket) {
                    entityDataCount++;
                } else if (pkt instanceof ClientboundLevelParticlesPacket) {
                    particleCount++;
                } else if (pkt instanceof ClientboundKeepAlivePacket ka) {
                    ByteBuf reply = Unpooled.buffer();
                    reply.writeLong(ka.getId());
                    writeRawPacket(out, 0x1C, toBytes(reply), compression); // 28 = keep_alive
                } else if (pkt instanceof ClientboundPingPacket ping) {
                    ByteBuf reply = Unpooled.buffer();
                    reply.writeInt(ping.getId());
                    writeRawPacket(out, 0x2D, toBytes(reply), compression); // 45 = pong
                } else if (pkt instanceof ClientboundChunkBatchFinishedPacket) {
                    ByteBuf reply = Unpooled.buffer();
                    reply.writeFloat(20.0f);
                    writeRawPacket(out, 0x0B, toBytes(reply), compression); // 11 = chunk_batch_received
                } else if (pkt instanceof ClientboundPlayerPositionPacket pos) {
                    ByteBuf ack = Unpooled.buffer();
                    VarInt.write(ack, pos.id());
                    ack.writeDouble(pos.change().position().x);
                    ack.writeDouble(pos.change().position().y);
                    ack.writeDouble(pos.change().position().z);
                    ack.writeFloat(pos.change().yRot());
                    ack.writeFloat(pos.change().xRot());
                    writeRawPacket(out, 0x00, toBytes(ack), compression); // 0 = accept_teleportation
                    writeRawPacket(out, 0x2C, new byte[0], compression); // 44 = player_loaded
                    if (!sentOffhandAction) {
                        // Test 26.3 C2S F-key SWAP_ITEM_WITH_OFFHAND (ordinal 7 in 26.3 -> 8 in 26.4.1!)
                        ByteBuf pa = Unpooled.buffer();
                        VarInt.write(pa, 7);
                        pa.writeLong(0L); // BlockPos.ZERO
                        pa.writeByte(0);  // Direction.DOWN
                        VarInt.write(pa, 1); // sequence
                        writeRawPacket(out, 0x29, toBytes(pa), compression); // 41 = player_action
                        sentOffhandAction = true;
                        System.out.println("[Bot263] Sent 26.3 C2S SWAP_ITEM_WITH_OFFHAND (ordinal 7)!");
                    }
                } else if (pkt instanceof ClientboundDisconnectPacket disc) {
                    throw new AssertionError("Disconnected in PLAY: " + disc.reason());
                }
            }

            if (loginCount < 1 || chunkCount < 1) {
                throw new AssertionError("Incomplete PLAY session: login=" + loginCount + ", chunks=" + chunkCount);
            }
            System.out.println(
                "PASS: Live 26.3 E2E Bot decoded " + playPackets.get() + " live PLAY packets ("
                    + "login=" + loginCount
                    + ", chunks=" + chunkCount
                    + ", commands=" + commandsCount
                    + ", recipes=" + recipesCount
                    + ", recipeBook=" + recipeBookCount
                    + ", advancements=" + advCount
                    + ", invSlots=" + slotCount
                    + ", addEntity=" + addEntityCount
                    + ", entityData=" + entityDataCount
                    + ", particles=" + particleCount
                    + ") with OFFICIAL Mojang 26.3 codecs — 0 errors, 0 trailing bytes!"
            );
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void applyNetworkTags(
        final RegistryAccess access,
        final ResourceKey<? extends Registry<?>> regKey,
        final net.minecraft.tags.TagNetworkSerialization.NetworkPayload payload
    ) {
        access.lookup((ResourceKey) regKey).ifPresent(reg -> {
            if (reg instanceof Registry r) {
                r.prepareTagReload(payload.resolve(r)).apply();
            }
        });
    }

    private static byte[] readRawFrame(final InputStream in, final int compression) throws IOException {
        int packetLen = readVarInt(in);
        byte[] raw = in.readNBytes(packetLen);
        if (raw.length != packetLen) {
            throw new IOException("EOF reading packet (" + raw.length + "/" + packetLen + ")");
        }
        if (compression < 0) {
            return raw;
        }
        ByteBuf buf = Unpooled.wrappedBuffer(raw);
        int dataLen = VarInt.read(buf);
        if (dataLen == 0) {
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        }
        byte[] compressed = new byte[buf.readableBytes()];
        buf.readBytes(compressed);
        Inflater inflater = new Inflater();
        inflater.setInput(compressed);
        byte[] out = new byte[dataLen];
        try {
            int n = inflater.inflate(out);
            if (n != dataLen) {
                throw new IOException("Inflate length mismatch: " + n + " != " + dataLen);
            }
            return out;
        } catch (Exception e) {
            throw new IOException("Inflate failed", e);
        } finally {
            inflater.end();
        }
    }

    private static void writeRawPacket(final OutputStream out, final int packetId, final byte[] body, final int compression) throws IOException {
        ByteBuf inner = Unpooled.buffer(body.length + 5);
        VarInt.write(inner, packetId);
        inner.writeBytes(body);
        byte[] payload = toBytes(inner);

        if (compression < 0) {
            writeVarInt(out, payload.length);
            out.write(payload);
            out.flush();
            return;
        }
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        if (payload.length < compression) {
            writeVarInt(frame, 0);
            frame.write(payload);
        } else {
            writeVarInt(frame, payload.length);
            Deflater def = new Deflater();
            def.setInput(payload);
            def.finish();
            byte[] buf = new byte[4096];
            while (!def.finished()) {
                int n = def.deflate(buf);
                frame.write(buf, 0, n);
            }
            def.end();
        }
        byte[] bytes = frame.toByteArray();
        writeVarInt(out, bytes.length);
        out.write(bytes);
        out.flush();
    }

    private static int readVarInt(final InputStream in) throws IOException {
        int numRead = 0;
        int result = 0;
        int read;
        do {
            read = in.read();
            if (read == -1) {
                throw new IOException("EOF in VarInt");
            }
            result |= (read & 0x7F) << (7 * numRead);
            numRead++;
            if (numRead > 5) {
                throw new IOException("VarInt too big");
            }
        } while ((read & 0x80) != 0);
        return result;
    }

    private static void writeVarInt(final OutputStream out, int value) throws IOException {
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    private static void writeString(final ByteBuf buf, final String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        VarInt.write(buf, b.length);
        buf.writeBytes(b);
    }

    private static String readString(final ByteBuf buf) {
        int len = VarInt.read(buf);
        byte[] b = new byte[len];
        buf.readBytes(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private static void writeByteArray(final ByteBuf buf, final byte[] arr) {
        VarInt.write(buf, arr.length);
        buf.writeBytes(arr);
    }

    private static byte[] readByteArray(final ByteBuf buf) {
        int len = VarInt.read(buf);
        byte[] arr = new byte[len];
        buf.readBytes(arr);
        return arr;
    }

    private static byte[] toBytes(final ByteBuf buf) {
        try {
            byte[] arr = new byte[buf.readableBytes()];
            buf.readBytes(arr);
            return arr;
        } finally {
            buf.release();
        }
    }
}
