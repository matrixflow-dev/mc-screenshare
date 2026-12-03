package io.github.tdual.screenshare.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.github.tdual.screenshare.client.capture.CaptureSource;
import io.github.tdual.screenshare.client.capture.ScreenCapturer;
import io.github.tdual.screenshare.client.rtc.DirectReceiver;
import io.github.tdual.screenshare.client.rtc.DirectSender;
import io.github.tdual.screenshare.client.rtc.Rtc;
import io.github.tdual.screenshare.net.ControlPayload;
import io.github.tdual.screenshare.net.FrameDownPayload;
import io.github.tdual.screenshare.net.FrameUpPayload;
import io.github.tdual.screenshare.net.SignalPayload;
import io.github.tdual.screenshare.net.StatePayload;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ScreenShareClient implements ClientModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("screenshare");

    private static final KeyMapping.Category CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath("screenshare", "main"));

    private final DirectSender directSender = new DirectSender(ScreenShareClient::sendSignal);
    private final Sharer sharer = new Sharer(directSender);
    private final Viewer viewer = new Viewer(this::onShown);
    private final DirectReceiver directReceiver = new DirectReceiver(ScreenShareClient::sendSignal, viewer::onDirectFrame,
            this::onDirect, r -> Minecraft.getInstance().execute(r));
    private final ViewOverlay overlay = new ViewOverlay(viewer, sharer);
    private Config config;
    private KeyMapping shareKey;
    private KeyMapping viewKey;

    @Override
    public void onInitializeClient() {
        config = Config.load();

        PayloadTypeRegistry.serverboundPlay().register(FrameUpPayload.TYPE, FrameUpPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ControlPayload.TYPE, ControlPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(FrameDownPayload.TYPE, FrameDownPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(StatePayload.TYPE, StatePayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(SignalPayload.TYPE, SignalPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SignalPayload.TYPE, SignalPayload.CODEC);

        ClientPlayNetworking.registerGlobalReceiver(FrameDownPayload.TYPE, (p, ctx) -> {
            if (overlay.mode() != ViewOverlay.Mode.OFF) {
                viewer.onChunk(p);
            }
        });
        ClientPlayNetworking.registerGlobalReceiver(StatePayload.TYPE, (p, ctx) -> onState(p));
        ClientPlayNetworking.registerGlobalReceiver(SignalPayload.TYPE, (p, ctx) -> {
            // HELLO and ANSWER are for us as a sharer; OFFER is for us as a watcher; BYE may be either.
            if (p.kind() != SignalPayload.OFFER) {
                directSender.onSignal(p.peer(), p.kind(), p.data());
            }
            if (p.kind() == SignalPayload.OFFER || p.kind() == SignalPayload.BYE) {
                directReceiver.onSignal(p.peer(), p.kind(), p.data());
            }
        });

        shareKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.screenshare.share", InputConstants.KEY_J, CATEGORY));
        viewKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.screenshare.view", InputConstants.KEY_K, CATEGORY));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (shareKey.consumeClick()) {
                toggleSharing();
            }
            while (viewKey.consumeClick()) {
                cycleView();
            }
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            sharer.stop(false);
            directReceiver.close();
            viewer.clear();
            overlay.setMode(ViewOverlay.Mode.OFF);
        }));

        // Development only: -Dscreenshare.selftest=true shares and watches your own screen on join.
        if (Boolean.getBoolean("screenshare.selftest")) {
            ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> client.execute(() -> {
                if (client.player != null && watch(client.player.getName().getString())) {
                    overlay.setMode(ViewOverlay.Mode.LARGE);
                    ScreenCapturer capturer = ScreenCapturer.forCurrentOs(config.capture);
                    try {
                        CaptureSource source = capturer.list().getFirst();
                        startSharing(capturer, source, Component.literal(source.name()));
                    } catch (Exception e) {
                        LOG.warn("selftest could not start sharing", e);
                        capturer.close();
                    }
                }
            }));
        }

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("screenshare", "overlay"), overlay);
        registerCommands();
    }

    private void toggleSharing() {
        if (sharer.isSharing()) {
            sharer.stop(true);
            say(Component.translatable("screenshare.share.stopped"));
            return;
        }
        if (!ClientPlayNetworking.canSend(FrameUpPayload.TYPE)) {
            say(Component.translatable("screenshare.unsupported"));
            return;
        }
        Minecraft.getInstance().gui.setScreen(new SourcePickerScreen(config, this::startSharing));
    }

    private void startSharing(ScreenCapturer capturer, CaptureSource source, Component label) {
        if (!ClientPlayNetworking.canSend(FrameUpPayload.TYPE)) {
            capturer.close(); // left the server while picking
            return;
        }
        sharer.start(config, capturer, source, msg -> say(Component.translatable("screenshare.share.failed", msg)));
        say(Component.translatable("screenshare.share.started", label, shareKey.getTranslatedKeyMessage()));
    }

    /** Off, then small, then large, then off again. */
    private void cycleView() {
        ViewOverlay.Mode next = switch (overlay.mode()) {
            case OFF -> ViewOverlay.Mode.SMALL;
            case SMALL -> ViewOverlay.Mode.LARGE;
            case LARGE -> ViewOverlay.Mode.OFF;
        };
        if (next == ViewOverlay.Mode.SMALL) {
            watch("");
        } else if (next == ViewOverlay.Mode.OFF) {
            unwatch();
        }
        overlay.setMode(next);
    }

    private boolean watch(String target) {
        if (!ClientPlayNetworking.canSend(ControlPayload.TYPE)) {
            say(Component.translatable("screenshare.unsupported"));
            return false;
        }
        directReceiver.close();
        viewer.clear();
        ClientPlayNetworking.send(new ControlPayload(ControlPayload.WATCH, target));
        return true;
    }

    private void unwatch() {
        directReceiver.close();
        if (ClientPlayNetworking.canSend(ControlPayload.TYPE)) {
            ClientPlayNetworking.send(new ControlPayload(ControlPayload.UNWATCH, ""));
        }
        viewer.clear();
    }

    /** We started showing {@code sharer}'s screen through the server; ask them for a direct connection too. */
    private void onShown(UUID sharer) {
        if (config.direct && ClientPlayNetworking.canSend(SignalPayload.TYPE)) {
            directReceiver.connect(sharer, config.stun);
        }
    }

    /** The direct connection started or stopped carrying frames; tell the server whether to relay to us. */
    private void onDirect(UUID sharer, boolean direct) {
        viewer.setDirect(direct);
        if (ClientPlayNetworking.canSend(ControlPayload.TYPE)) {
            ClientPlayNetworking.send(new ControlPayload(direct ? ControlPayload.DIRECT_ON : ControlPayload.DIRECT_OFF,
                    sharer.toString()));
        }
        LOG.info("{} {}'s screen", direct ? "receiving directly" : "back to the server relay for", viewer.shownName());
    }

    /** Called from any thread; network sends happen on the client thread. */
    private static void sendSignal(UUID peer, int kind, byte[] data) {
        Minecraft.getInstance().execute(() -> {
            if (ClientPlayNetworking.canSend(SignalPayload.TYPE)) {
                ClientPlayNetworking.send(new SignalPayload(peer, kind, data));
            }
        });
    }

    private void onState(StatePayload p) {
        Minecraft mc = Minecraft.getInstance();
        boolean self = mc.player != null && mc.player.getUUID().equals(p.sharer());
        if (p.op() == StatePayload.RELAY_ON || p.op() == StatePayload.RELAY_OFF) {
            if (self) {
                sharer.setRelayNeeded(p.op() == StatePayload.RELAY_ON);
            }
        } else if (p.op() == StatePayload.STARTED) {
            if (!self) {
                say(Component.translatable("screenshare.state.started", p.sharerName(), viewKey.getTranslatedKeyMessage()));
            }
        } else if (p.op() == StatePayload.STOPPED) {
            if (p.sharer().equals(viewer.shownSharer())) {
                directReceiver.close();
            }
            viewer.onSharerStopped(p.sharer());
            if (self && sharer.isSharing()) {
                // The server ended our share (for example, a limit was hit).
                sharer.stop(false);
            }
            if (!self) {
                say(Component.translatable("screenshare.state.stopped", p.sharerName()));
            }
        }
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> dispatcher.register(
                ClientCommands.literal("ss")
                        .then(ClientCommands.literal("watch")
                                .then(ClientCommands.argument("player", StringArgumentType.word())
                                        .executes(c -> {
                                            if (watch(StringArgumentType.getString(c, "player"))
                                                    && overlay.mode() == ViewOverlay.Mode.OFF) {
                                                overlay.setMode(ViewOverlay.Mode.SMALL);
                                            }
                                            return 1;
                                        })))
                        .then(ClientCommands.literal("off").executes(c -> {
                            unwatch();
                            overlay.setMode(ViewOverlay.Mode.OFF);
                            return 1;
                        }))
                        .then(ClientCommands.literal("status").executes(c -> {
                            showStatus();
                            return 1;
                        }))
                        .then(ClientCommands.literal("reload").executes(c -> {
                            config = Config.load();
                            c.getSource().sendFeedback(Component.translatable("screenshare.reloaded"));
                            return 1;
                        }))));
    }

    /**
     * /ss status: how this client is sharing and watching right now. Everything comes from this client, nothing is
     * asked of the server, so it cannot tell who is watching our screen through the relay.
     */
    private void showStatus() {
        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable("screenshare.status.title"));
        lines.add(Component.translatable(ClientPlayNetworking.canSend(SignalPayload.TYPE) ? "screenshare.status.server.direct"
                : ClientPlayNetworking.canSend(FrameUpPayload.TYPE) ? "screenshare.status.server.relay_only"
                : "screenshare.status.server.missing"));
        lines.add(Component.translatable("screenshare.status.webrtc." + (config.direct ? Rtc.state() : "disabled")));

        // Routes come from libwebrtc asynchronously; print everything together once they are in.
        CompletableFuture<List<Component>> sharing;
        String method = sharer.captureMethod();
        if (method == null) {
            sharing = CompletableFuture.completedFuture(List.of(Component.translatable("screenshare.status.sharing.off")));
        } else {
            Component header = Component.translatable("screenshare.status.sharing.on",
                    Component.translatable("screenshare.status.capture." + method),
                    Component.translatable(sharer.isRelayNeeded() ? "screenshare.status.relay.on" : "screenshare.status.relay.off"));
            sharing = directSender.describe().thenApply(routes -> {
                List<Component> out = new ArrayList<>(List.of(header));
                if (routes.isEmpty()) {
                    out.add(Component.translatable("screenshare.status.direct_none"));
                }
                routes.forEach((watcher, route) -> out.add(Component.translatable("screenshare.status.direct_peer",
                        playerName(watcher), route)));
                out.add(Component.translatable("screenshare.status.relay_note"));
                return out;
            });
        }

        CompletableFuture<List<Component>> watching;
        if (overlay.mode() == ViewOverlay.Mode.OFF) {
            watching = CompletableFuture.completedFuture(List.of(Component.translatable("screenshare.status.watching.off")));
        } else if (viewer.shownSharer() == null) {
            watching = CompletableFuture.completedFuture(List.of(Component.translatable("screenshare.status.watching.waiting")));
        } else if (!viewer.isDirect()) {
            watching = CompletableFuture.completedFuture(List.of(Component.translatable("screenshare.status.watching.relay",
                    viewer.shownName())));
        } else {
            String name = viewer.shownName();
            watching = directReceiver.describe().thenApply(route -> List.of(Component.translatable(
                    "screenshare.status.watching.direct", name, route == null ? "?" : route)));
        }

        sharing.thenCombine(watching, (s, w) -> {
            lines.addAll(s);
            lines.addAll(w);
            return lines;
        }).whenComplete((all, e) -> Minecraft.getInstance().execute(() -> {
            if (e != null) {
                LOG.warn("could not collect the status", e);
            }
            (all != null ? all : lines).forEach(ScreenShareClient::say);
        }));
    }

    private static String playerName(UUID id) {
        ClientPacketListener connection = Minecraft.getInstance().getConnection();
        PlayerInfo info = connection == null ? null : connection.getPlayerInfo(id);
        return info == null ? id.toString() : info.getProfile().name();
    }

    private static void say(Component message) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.sendSystemMessage(message);
        }
    }
}
