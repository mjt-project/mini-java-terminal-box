package com.mjt.box.paper;

import com.mjt.box.i18n.I18n;
import com.mjt.box.network.multiplexer.ProtocolSniffer;
import com.mjt.box.ui.OutputLogger;

import org.bukkit.Server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Netty Pipeline Bridge enabling PaperMC / SpigotMC to keep owning the public
 * Minecraft port (25565)
 * while transparently forwarding non-Minecraft protocols (SSH, SFTP, HTTP,
 * HTTPS/TLS, custom TCP)
 * to MJTBox's internal Smart Multiplexer over loopback without opening any
 * additional public port.
 */
public class PaperPortBridge {

    private static final String ACCEPTOR_HANDLER_NAME = "mjtbox_acceptor_bridge";
    private static final String CHILD_HANDLER_NAME = "mjtbox_conn_bridge";
    private static final int SNIFF_TIMEOUT_MS = 1500;
    private static final int SNIFF_MAX_WAIT_BYTES = 16;

    public enum SniffAction {
        NEED_MORE_BYTES,
        PASS_TO_MINECRAFT,
        RELAY_TO_SMARTPLEX
    }

    private final Server bukkitServer;
    private final int paperPort;
    private final Supplier<Integer> internalMuxPortSupplier;

    private final List<Object> hookedServerChannels = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService timerScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "MJTBox-PortBridge-Timer");
        t.setDaemon(true);
        return t;
    });
    private volatile Thread hookRetryThread;
    private volatile boolean active = false;
    private volatile boolean running = false;

    // Reflected Netty types loaded from Paper's runtime classloader
    private ClassLoader nettyClassLoader;
    private Class<?> channelFutureClass;
    private Class<?> channelClass;
    private Class<?> channelHandlerClass;
    private Class<?> channelInboundHandlerClass;
    private Class<?> byteBufClass;
    private Method wrappedBufferMethod;

    // Public interface Methods cached so package-private Netty subclasses (e.g.
    // DefaultChannelPipeline) never hit IllegalAccessException
    private Method futureChannelMethod;
    private Method channelPipelineMethod;
    private Method channelEventLoopMethod;
    private Method channelWriteAndFlushMethod;
    private Method channelCloseMethod;
    private Method pipelineGetMethod;
    private Method pipelineRemoveMethod;
    private Method pipelineAddFirstMethod;
    private Method pipelineNamesMethod;
    private Method pipelineFireChannelReadMethod;
    private Method pipelineFireChannelReadCompleteMethod;
    private Method executorExecuteMethod;
    private Method ctxFireChannelReadMethod;
    private Method ctxFireChannelActiveMethod;
    private Method ctxFireChannelInactiveMethod;
    private Method ctxFireChannelRegisteredMethod;
    private Method ctxFireChannelUnregisteredMethod;
    private Method ctxFireChannelReadCompleteMethod;
    private Method ctxFireChannelWritabilityChangedMethod;
    private Method ctxFireUserEventTriggeredMethod;
    private Method ctxFireExceptionCaughtMethod;
    private Method byteBufReadableBytesMethod;
    private Method byteBufReaderIndexMethod;
    private Method byteBufGetBytesMethod;
    private Method byteBufReadBytesMethod;
    private Method byteBufReleaseMethod;

    public PaperPortBridge(Server bukkitServer, int paperPort, Supplier<Integer> internalMuxPortSupplier) {
        this.bukkitServer = bukkitServer;
        this.paperPort = paperPort;
        this.internalMuxPortSupplier = internalMuxPortSupplier;
    }

    public boolean start() {
        this.running = true;
        if (tryHookChannels()) {
            this.active = true;
            return true;
        }
        // In case Paper binds its Netty TCP channel slightly after onEnable (e.g.
        // startup phase)
        this.hookRetryThread = new Thread(() -> {
            for (int attempt = 0; attempt < 60 && running && !active; attempt++) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    break;
                }
                if (tryHookChannels()) {
                    this.active = true;
                    OutputLogger.success(I18n.t("paper.port_bridge_active",
                            paperPort, internalMuxPortSupplier.get()));
                    return;
                }
            }
            if (running && !active) {
                OutputLogger.warning(I18n.t("paper.port_bridge_failed", paperPort));
            }
        }, "MJTBox-PortBridge-Hook");
        this.hookRetryThread.setDaemon(true);
        this.hookRetryThread.start();
        return false;
    }

    public void stop() {
        this.running = false;
        this.active = false;
        if (hookRetryThread != null) {
            hookRetryThread.interrupt();
            hookRetryThread = null;
        }
        for (Object serverChan : hookedServerChannels) {
            try {
                Object pipeline = invokeM(channelPipelineMethod, serverChan);
                if (pipeline != null && invokeM(pipelineGetMethod, pipeline, ACCEPTOR_HANDLER_NAME) != null) {
                    invokeM(pipelineRemoveMethod, pipeline, ACCEPTOR_HANDLER_NAME);
                }
            } catch (Exception ignored) {
            }
        }
        hookedServerChannels.clear();
        timerScheduler.shutdownNow();
    }

    public boolean isActive() {
        return active;
    }

    /**
     * Evaluates incoming initial bytes to determine whether the connection belongs
     * to PaperMC (Minecraft)
     * or should be relayed cleanly to MJTBox Smart Multiplexer.
     */
    public static SniffAction evaluateInitialBytes(byte[] data, int length, boolean timeoutReached) {
        if (data == null || length <= 0) {
            return timeoutReached ? SniffAction.PASS_TO_MINECRAFT : SniffAction.NEED_MORE_BYTES;
        }
        if (ProtocolSniffer.isSsh(data, length)
                || ProtocolSniffer.isHttp(data, length)
                || ProtocolSniffer.isTls(data, length)
                || ProtocolSniffer.isFtpClientHint(data, length)) {
            return SniffAction.RELAY_TO_SMARTPLEX;
        }
        if (ProtocolSniffer.isMinecraft(data, length)) {
            return SniffAction.PASS_TO_MINECRAFT;
        }
        if (!timeoutReached && (length < SNIFF_MAX_WAIT_BYTES
                || ProtocolSniffer.isIncompleteMinecraftHandshake(data, length))) {
            return SniffAction.NEED_MORE_BYTES;
        }
        return SniffAction.RELAY_TO_SMARTPLEX;
    }

    private boolean tryHookChannels() {
        if (bukkitServer == null) {
            return false;
        }
        try {
            if (!initNettyClasses(bukkitServer.getClass().getClassLoader())) {
                return false;
            }
            Object mcServer = findMinecraftServer(bukkitServer);
            if (mcServer == null) {
                return false;
            }
            Object serverConn = findServerConnection(mcServer);
            if (serverConn == null) {
                return false;
            }
            List<Object> futures = collectChannelFutures(serverConn);
            int newlyHooked = 0;
            for (Object future : futures) {
                Object serverChannel = invokeM(futureChannelMethod, future);
                if (serverChannel == null || !channelClass.isInstance(serverChannel)) {
                    continue;
                }
                Object pipeline = invokeM(channelPipelineMethod, serverChannel);
                if (pipeline == null) {
                    continue;
                }
                Object existing = invokeM(pipelineGetMethod, pipeline, ACCEPTOR_HANDLER_NAME);
                if (existing == null) {
                    Object acceptorProxy = createServerAcceptorProxy();
                    invokeM(pipelineAddFirstMethod, pipeline, ACCEPTOR_HANDLER_NAME, acceptorProxy);
                    hookedServerChannels.add(serverChannel);
                    newlyHooked++;
                } else if (!hookedServerChannels.contains(serverChannel)) {
                    hookedServerChannels.add(serverChannel);
                    newlyHooked++;
                }
            }
            return newlyHooked > 0 || !hookedServerChannels.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean initNettyClasses(ClassLoader cl) {
        if (this.channelClass != null) {
            return true;
        }
        try {
            this.nettyClassLoader = cl;
            this.channelFutureClass = Class.forName("io.netty.channel.ChannelFuture", false, cl);
            this.channelClass = Class.forName("io.netty.channel.Channel", false, cl);
            Class<?> pipelineCls = Class.forName("io.netty.channel.ChannelPipeline", false, cl);
            this.channelHandlerClass = Class.forName("io.netty.channel.ChannelHandler", false, cl);
            this.channelInboundHandlerClass = Class.forName("io.netty.channel.ChannelInboundHandler", false, cl);
            Class<?> ctxCls = Class.forName("io.netty.channel.ChannelHandlerContext", false, cl);
            this.byteBufClass = Class.forName("io.netty.buffer.ByteBuf", false, cl);
            Class<?> unpooledCls = Class.forName("io.netty.buffer.Unpooled", false, cl);
            this.wrappedBufferMethod = unpooledCls.getMethod("wrappedBuffer", byte[].class);

            this.futureChannelMethod = this.channelFutureClass.getMethod("channel");
            this.channelPipelineMethod = this.channelClass.getMethod("pipeline");
            this.channelEventLoopMethod = this.channelClass.getMethod("eventLoop");
            this.channelWriteAndFlushMethod = this.channelClass.getMethod("writeAndFlush", Object.class);
            this.channelCloseMethod = this.channelClass.getMethod("close");

            this.pipelineGetMethod = pipelineCls.getMethod("get", String.class);
            this.pipelineRemoveMethod = pipelineCls.getMethod("remove", String.class);
            this.pipelineAddFirstMethod = pipelineCls.getMethod("addFirst", String.class, channelHandlerClass);
            this.pipelineNamesMethod = pipelineCls.getMethod("names");
            this.pipelineFireChannelReadMethod = pipelineCls.getMethod("fireChannelRead", Object.class);
            this.pipelineFireChannelReadCompleteMethod = pipelineCls.getMethod("fireChannelReadComplete");
            this.executorExecuteMethod = java.util.concurrent.Executor.class.getMethod("execute", Runnable.class);

            this.ctxFireChannelReadMethod = ctxCls.getMethod("fireChannelRead", Object.class);
            this.ctxFireChannelActiveMethod = ctxCls.getMethod("fireChannelActive");
            this.ctxFireChannelInactiveMethod = ctxCls.getMethod("fireChannelInactive");
            this.ctxFireChannelRegisteredMethod = ctxCls.getMethod("fireChannelRegistered");
            this.ctxFireChannelUnregisteredMethod = ctxCls.getMethod("fireChannelUnregistered");
            this.ctxFireChannelReadCompleteMethod = ctxCls.getMethod("fireChannelReadComplete");
            this.ctxFireChannelWritabilityChangedMethod = ctxCls.getMethod("fireChannelWritabilityChanged");
            this.ctxFireUserEventTriggeredMethod = ctxCls.getMethod("fireUserEventTriggered", Object.class);
            this.ctxFireExceptionCaughtMethod = ctxCls.getMethod("fireExceptionCaught", Throwable.class);

            this.byteBufReadableBytesMethod = this.byteBufClass.getMethod("readableBytes");
            this.byteBufReaderIndexMethod = this.byteBufClass.getMethod("readerIndex");
            this.byteBufGetBytesMethod = this.byteBufClass.getMethod("getBytes", int.class, byte[].class);
            this.byteBufReadBytesMethod = this.byteBufClass.getMethod("readBytes", byte[].class);
            this.byteBufReleaseMethod = this.byteBufClass.getMethod("release");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private Object createServerAcceptorProxy() {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            switch (name) {
                case "channelRead":
                    if (args != null && args.length == 2) {
                        Object ctx = args[0];
                        Object msg = args[1];
                        invokeM(ctxFireChannelReadMethod, ctx, msg);
                        if (msg != null && channelClass.isInstance(msg)) {
                            Object eventLoop = safeInvokeM(channelEventLoopMethod, msg);
                            Runnable attachTask = () -> attachChildBridge(msg);
                            if (eventLoop != null) {
                                safeInvokeM(executorExecuteMethod, eventLoop, attachTask);
                            } else {
                                attachTask.run();
                            }
                        }
                    }
                    return null;
                case "channelActive":
                case "channelInactive":
                case "channelRegistered":
                case "channelUnregistered":
                case "channelReadComplete":
                case "channelWritabilityChanged":
                    if (args != null && args.length >= 1) {
                        forwardNoArgEvent(args[0], name);
                    }
                    return null;
                case "userEventTriggered":
                    if (args != null && args.length == 2) {
                        safeInvokeM(ctxFireUserEventTriggeredMethod, args[0], args[1]);
                    }
                    return null;
                case "exceptionCaught":
                    if (args != null && args.length == 2) {
                        safeInvokeM(ctxFireExceptionCaughtMethod, args[0], args[1]);
                    }
                    return null;
                case "equals":
                    return args != null && args.length == 1 && proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "MJTBoxAcceptorBridge";
                default:
                    return null;
            }
        };
        return Proxy.newProxyInstance(
                nettyClassLoader,
                new Class<?>[] { channelInboundHandlerClass, channelHandlerClass },
                handler);
    }

    private void attachChildBridge(Object childChannel) {
        try {
            Object pipeline = safeInvokeM(channelPipelineMethod, childChannel);
            if (pipeline == null) {
                return;
            }
            if (safeInvokeM(pipelineGetMethod, pipeline, CHILD_HANDLER_NAME) != null) {
                return;
            }
            ChildBridgeSession session = new ChildBridgeSession(childChannel);
            Object childProxy = Proxy.newProxyInstance(
                    nettyClassLoader,
                    new Class<?>[] { channelInboundHandlerClass, channelHandlerClass },
                    session);
            invokeM(pipelineAddFirstMethod, pipeline, CHILD_HANDLER_NAME, childProxy);
        } catch (Throwable ignored) {
        }
    }

    private final class ChildBridgeSession implements InvocationHandler {
        private static final int STATE_SNIFFING = 0;
        private static final int STATE_PASSTHROUGH_MC = 1;
        private static final int STATE_RELAYING = 2;
        private static final int STATE_CLOSED = 3;

        private final Object childChannel;
        private final ByteArrayOutputStream sniffBuf = new ByteArrayOutputStream(256);
        private final AtomicInteger state = new AtomicInteger(STATE_SNIFFING);
        private volatile Socket backendSocket;
        private volatile OutputStream backendOut;
        private volatile ScheduledFuture<?> timeoutTask;
        private volatile Object lastCtx;

        ChildBridgeSession(Object childChannel) {
            this.childChannel = childChannel;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            switch (name) {
                case "channelActive":
                    scheduleSniffTimeout(args != null && args.length > 0 ? args[0] : null);
                    if (args != null && args.length > 0) {
                        forwardNoArgEvent(args[0], "channelActive");
                    }
                    return null;
                case "channelRead":
                    if (args != null && args.length == 2) {
                        onChannelRead(args[0], args[1]);
                    }
                    return null;
                case "channelReadComplete":
                    if (args != null && args.length > 0 && state.get() == STATE_PASSTHROUGH_MC) {
                        forwardNoArgEvent(args[0], "channelReadComplete");
                    }
                    return null;
                case "channelInactive":
                    cleanupRelay();
                    if (args != null && args.length > 0 && state.get() != STATE_RELAYING) {
                        forwardNoArgEvent(args[0], "channelInactive");
                    }
                    return null;
                case "channelRegistered":
                case "channelUnregistered":
                case "channelWritabilityChanged":
                    if (args != null && args.length > 0 && state.get() != STATE_RELAYING) {
                        forwardNoArgEvent(args[0], name);
                    }
                    return null;
                case "userEventTriggered":
                    if (args != null && args.length == 2 && state.get() != STATE_RELAYING) {
                        safeInvokeM(ctxFireUserEventTriggeredMethod, args[0], args[1]);
                    }
                    return null;
                case "exceptionCaught":
                    cleanupRelay();
                    if (args != null && args.length == 2 && state.get() != STATE_RELAYING) {
                        safeInvokeM(ctxFireExceptionCaughtMethod, args[0], args[1]);
                    } else {
                        closeChannelQuietly();
                    }
                    return null;
                case "handlerAdded":
                    if (state.get() == STATE_SNIFFING) {
                        scheduleSniffTimeout(args != null && args.length > 0 ? args[0] : null);
                    }
                    return null;
                case "handlerRemoved":
                    cancelTimeout();
                    return null;
                case "equals":
                    return args != null && args.length == 1 && proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "MJTBoxChildBridge";
                default:
                    return null;
            }
        }

        private void scheduleSniffTimeout(Object ctx) {
            if (ctx != null) {
                this.lastCtx = ctx;
            }
            if (timeoutTask != null || !running) {
                return;
            }
            try {
                this.timeoutTask = timerScheduler.schedule(() -> {
                    if (state.get() != STATE_SNIFFING) {
                        return;
                    }
                    Object eventLoop = safeInvokeM(channelEventLoopMethod, childChannel);
                    Runnable check = () -> {
                        if (state.get() != STATE_SNIFFING) {
                            return;
                        }
                        byte[] buffered = sniffBuf.toByteArray();
                        SniffAction action = evaluateInitialBytes(buffered, buffered.length, true);
                        if (action == SniffAction.RELAY_TO_SMARTPLEX) {
                            beginRelay(lastCtx, buffered);
                        } else {
                            handoffToMinecraft(lastCtx, buffered);
                        }
                    };
                    if (eventLoop != null) {
                        safeInvokeM(executorExecuteMethod, eventLoop, check);
                    } else {
                        check.run();
                    }
                }, SNIFF_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
        }

        private void onChannelRead(Object ctx, Object msg) {
            this.lastCtx = ctx;
            if (msg == null || !byteBufClass.isInstance(msg)) {
                safeInvokeM(ctxFireChannelReadMethod, ctx, msg);
                return;
            }

            int curState = state.get();
            if (curState == STATE_PASSTHROUGH_MC) {
                safeInvokeM(ctxFireChannelReadMethod, ctx, msg);
                return;
            }

            // Fast zero-copy path for first packet: peek without modifying readerIndex or
            // releasing pooled ByteBuf.
            // Preserves original pooled/direct ByteBuf for Paper, ViaVersion, ViaBackwards,
            // and ProtocolLib.
            if (curState == STATE_SNIFFING && sniffBuf.size() == 0) {
                byte[] peek = peekByteBuf(msg, 16384);
                if (peek.length == 0) {
                    return;
                }
                SniffAction quickAction = evaluateInitialBytes(peek, peek.length, false);
                if (quickAction == SniffAction.PASS_TO_MINECRAFT) {
                    if (state.compareAndSet(STATE_SNIFFING, STATE_PASSTHROUGH_MC)) {
                        cancelTimeout();
                        safeInvokeM(ctxFireChannelReadMethod, ctx, msg);
                        removeSelfFromPipeline();
                    }
                    return;
                }
            }

            byte[] chunk = drainAndReleaseByteBuf(msg);
            if (chunk.length == 0) {
                return;
            }

            if (curState == STATE_RELAYING) {
                OutputStream out = backendOut;
                if (out != null) {
                    try {
                        out.write(chunk);
                        out.flush();
                    } catch (IOException e) {
                        cleanupRelay();
                        closeChannelQuietly();
                    }
                }
                return;
            }

            if (curState == STATE_SNIFFING) {
                try {
                    sniffBuf.write(chunk);
                } catch (IOException ignored) {
                }
                byte[] accumulated = sniffBuf.toByteArray();
                SniffAction action = evaluateInitialBytes(accumulated, accumulated.length, false);
                if (action == SniffAction.PASS_TO_MINECRAFT) {
                    handoffToMinecraft(ctx, accumulated);
                } else if (action == SniffAction.RELAY_TO_SMARTPLEX) {
                    beginRelay(ctx, accumulated);
                }
            }
        }

        private void handoffToMinecraft(Object ctx, byte[] accumulated) {
            if (!state.compareAndSet(STATE_SNIFFING, STATE_PASSTHROUGH_MC)) {
                return;
            }
            cancelTimeout();
            try {
                removeSelfFromPipeline();
                if (accumulated != null && accumulated.length > 0) {
                    Object wrapped = wrappedBufferMethod.invoke(null, accumulated);
                    Object pipeline = safeInvokeM(channelPipelineMethod, childChannel);
                    if (pipeline != null && pipelineFireChannelReadMethod != null) {
                        safeInvokeM(pipelineFireChannelReadMethod, pipeline, wrapped);
                        safeInvokeM(pipelineFireChannelReadCompleteMethod, pipeline);
                    } else if (ctx != null) {
                        safeInvokeM(ctxFireChannelReadMethod, ctx, wrapped);
                        safeInvokeM(ctxFireChannelReadCompleteMethod, ctx);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private void removeSelfFromPipeline() {
            Object pipeline = safeInvokeM(channelPipelineMethod, childChannel);
            if (pipeline != null
                    && safeInvokeM(pipelineGetMethod, pipeline, CHILD_HANDLER_NAME) != null) {
                safeInvokeM(pipelineRemoveMethod, pipeline, CHILD_HANDLER_NAME);
            }
        }

        private byte[] peekByteBuf(Object byteBuf, int maxPeekBytes) {
            try {
                int len = ((Number) byteBufReadableBytesMethod.invoke(byteBuf)).intValue();
                if (len <= 0) {
                    return new byte[0];
                }
                int rIdx = ((Number) byteBufReaderIndexMethod.invoke(byteBuf)).intValue();
                byte[] out = new byte[Math.min(len, maxPeekBytes)];
                byteBufGetBytesMethod.invoke(byteBuf, rIdx, out);
                return out;
            } catch (Throwable t) {
                return new byte[0];
            }
        }

        private void beginRelay(Object ctx, byte[] accumulated) {
            if (!state.compareAndSet(STATE_SNIFFING, STATE_RELAYING)) {
                return;
            }
            cancelTimeout();
            int targetPort = internalMuxPortSupplier != null ? internalMuxPortSupplier.get() : -1;
            if (targetPort <= 0) {
                cleanupRelay();
                closeChannelQuietly();
                return;
            }
            try {
                stripPaperPipelineHandlers();
                Socket sock = new Socket();
                sock.setTcpNoDelay(true);
                sock.connect(new InetSocketAddress("127.0.0.1", targetPort), 2500);
                OutputStream out = sock.getOutputStream();
                if (accumulated != null && accumulated.length > 0) {
                    out.write(accumulated);
                    out.flush();
                }
                this.backendSocket = sock;
                this.backendOut = out;

                Thread pump = new Thread(() -> pumpBackendToNetty(sock),
                        "MJTBox-Bridge-" + targetPort);
                pump.setDaemon(true);
                pump.start();
            } catch (IOException e) {
                cleanupRelay();
                closeChannelQuietly();
            }
        }

        private void stripPaperPipelineHandlers() {
            try {
                Object pipeline = safeInvokeM(channelPipelineMethod, childChannel);
                if (pipeline == null) {
                    return;
                }
                Object namesObj = safeInvokeM(pipelineNamesMethod, pipeline);
                if (namesObj instanceof List<?>) {
                    List<String> copy = new ArrayList<>();
                    for (Object n : (List<?>) namesObj) {
                        if (n != null) {
                            copy.add(String.valueOf(n));
                        }
                    }
                    for (String handlerName : copy) {
                        if (!CHILD_HANDLER_NAME.equals(handlerName)) {
                            safeInvokeM(pipelineRemoveMethod, pipeline, handlerName);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private void pumpBackendToNetty(Socket sock) {
            byte[] buf = new byte[16384];
            try (InputStream in = sock.getInputStream()) {
                int read;
                while (state.get() == STATE_RELAYING && (read = in.read(buf)) != -1) {
                    byte[] copy = Arrays.copyOf(buf, read);
                    Object nettyBuf = wrappedBufferMethod.invoke(null, copy);
                    safeInvokeM(channelWriteAndFlushMethod, childChannel, nettyBuf);
                }
            } catch (Throwable ignored) {
            } finally {
                cleanupRelay();
                closeChannelQuietly();
            }
        }

        private byte[] drainAndReleaseByteBuf(Object byteBuf) {
            try {
                int len = ((Number) byteBufReadableBytesMethod.invoke(byteBuf)).intValue();
                if (len <= 0) {
                    return new byte[0];
                }
                byte[] out = new byte[len];
                byteBufReadBytesMethod.invoke(byteBuf, out);
                return out;
            } catch (Throwable t) {
                return new byte[0];
            } finally {
                try {
                    byteBufReleaseMethod.invoke(byteBuf);
                } catch (Throwable ignored) {
                }
            }
        }

        private void cancelTimeout() {
            ScheduledFuture<?> t = this.timeoutTask;
            if (t != null) {
                t.cancel(false);
                this.timeoutTask = null;
            }
        }

        private void cleanupRelay() {
            state.set(STATE_CLOSED);
            cancelTimeout();
            Socket s = this.backendSocket;
            this.backendSocket = null;
            this.backendOut = null;
            if (s != null) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }

        private void closeChannelQuietly() {
            safeInvokeM(channelCloseMethod, childChannel);
        }
    }

    private void forwardNoArgEvent(Object ctx, String eventMethod) {
        Method target;
        switch (eventMethod) {
            case "channelActive":
                target = ctxFireChannelActiveMethod;
                break;
            case "channelInactive":
                target = ctxFireChannelInactiveMethod;
                break;
            case "channelRegistered":
                target = ctxFireChannelRegisteredMethod;
                break;
            case "channelUnregistered":
                target = ctxFireChannelUnregisteredMethod;
                break;
            case "channelReadComplete":
                target = ctxFireChannelReadCompleteMethod;
                break;
            case "channelWritabilityChanged":
                target = ctxFireChannelWritabilityChangedMethod;
                break;
            default:
                return;
        }
        safeInvokeM(target, ctx);
    }

    private static Object findMinecraftServer(Server bukkitServer) {
        try {
            Method m = bukkitServer.getClass().getMethod("getServer");
            Object res = m.invoke(bukkitServer);
            if (res != null) {
                return res;
            }
        } catch (Throwable ignored) {
        }
        return findFieldByTypeName(bukkitServer, "MinecraftServer", "DedicatedServer");
    }

    private static Object findServerConnection(Object mcServer) {
        for (String mName : new String[] { "getConnection", "getServerConnection" }) {
            try {
                Method m = mcServer.getClass().getMethod(mName);
                Object res = m.invoke(mcServer);
                if (res != null) {
                    return res;
                }
            } catch (Throwable ignored) {
            }
        }
        return findFieldByTypeName(mcServer, "ServerConnection", "ServerConnectionListener");
    }

    private List<Object> collectChannelFutures(Object serverConn) {
        List<Object> results = new ArrayList<>();
        Class<?> cls = serverConn.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (!List.class.isAssignableFrom(f.getType())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object listVal = f.get(serverConn);
                    if (listVal instanceof List<?>) {
                        synchronized (listVal) {
                            for (Object elem : (List<?>) listVal) {
                                if (elem != null && channelFutureClass.isInstance(elem)) {
                                    results.add(elem);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return results;
    }

    private static Object findFieldByTypeName(Object instance, String... typeSubstrings) {
        Class<?> cls = instance.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                String tName = f.getType().getSimpleName().toLowerCase(Locale.ROOT);
                for (String sub : typeSubstrings) {
                    if (tName.contains(sub.toLowerCase(Locale.ROOT))) {
                        try {
                            f.setAccessible(true);
                            Object val = f.get(instance);
                            if (val != null) {
                                return val;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static Object invokeM(Method m, Object target, Object... args) throws Exception {
        return m.invoke(target, args);
    }

    private static Object safeInvokeM(Method m, Object target, Object... args) {
        if (m == null || target == null) {
            return null;
        }
        try {
            return m.invoke(target, args);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
