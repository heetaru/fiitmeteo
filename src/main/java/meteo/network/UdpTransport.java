package meteo.network;

import meteo.logging.Log;
import meteo.protocol.BinaryCodec;
import meteo.protocol.Message;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.Arrays;
import java.util.function.BiConsumer;

public class UdpTransport implements AutoCloseable {
    private final DatagramSocket socket;
    private final BinaryCodec codec;
    private final Log log;
    private final Logger logger;

    public UdpTransport(InetSocketAddress bind, BinaryCodec codec, Log log, String role)
            throws SocketException {
        this.codec = codec;
        this.log = log;
        logger = log.logger(role);
        socket = new DatagramSocket(null);
        try {
            socket.bind(bind);
        } catch (SocketException | RuntimeException exception) {
            socket.close();
            throw exception;
        }
    }

    public InetSocketAddress address() {
        return (InetSocketAddress) socket.getLocalSocketAddress();
    }

    public void start(BiConsumer<BinaryCodec.Decoded, InetSocketAddress> handler) {
        Thread receiver = new Thread(() -> receiveLoop(handler), logger.getName() + "-receiver");
        receiver.setDaemon(true);
        receiver.start();
    }

    private void receiveLoop(BiConsumer<BinaryCodec.Decoded, InetSocketAddress> handler) {
        while (!socket.isClosed()) {
            try {
                byte[] buffer = new byte[2049];
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                socket.receive(packet);
                // decode only the received bytes
                BinaryCodec.Decoded decoded = codec.decode(Arrays.copyOf(buffer, packet.getLength()));
                Logger messageLogger = messageLogger(decoded.message());
                String text = Log.renderMessage(decoded.message(), decoded.crc());
                if (decoded.valid()) {
                    messageLogger.info(Log.MESSAGE, "Received from {}: {}", packet.getSocketAddress(), text);
                } else {
                    messageLogger.warn(Log.MESSAGE, "Received from {}: {}", packet.getSocketAddress(), text);
                }
                handler.accept(decoded, (InetSocketAddress) packet.getSocketAddress());
            } catch (IOException exception) {
                if (socket.isClosed()) {
                    return;
                }
                if (networkUnavailable(exception)) {
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                } else {
                    logger.warn(Log.SYSTEM, "UDP receive failed: {}", exception.getMessage());
                }
            } catch (RuntimeException exception) {
                logger.warn(Log.SYSTEM, "Malformed or unsupported message", exception);
            }
        }
    }

    public void send(Message message, InetSocketAddress target, boolean corrupt) {
        byte[] bytes = codec.encode(message, corrupt);
        Logger messageLogger = messageLogger(message);
        try {
            socket.send(new DatagramPacket(bytes, bytes.length, target));
            // log the checksum actually sent
            BinaryCodec.Decoded decoded = codec.decode(bytes);
            String text = Log.renderMessage(message, decoded.crc());
            if (decoded.valid()) {
                messageLogger.info(Log.MESSAGE, "Sent to {}: {}", target, text);
            } else {
                messageLogger.warn(Log.MESSAGE, "Sent to {}: {}", target, text);
            }
        } catch (IOException exception) {
            if (networkUnavailable(exception)) {
                if (message.kind == Message.Kind.KEEPALIVE) {
                    messageLogger.info(Log.SYSTEM, "KEEPALIVE attempt for {}:{} (link unavailable)",
                            message.sensorType.label, message.sensorId);
                }
                return;
            }
            messageLogger.warn(Log.SYSTEM, "Could not send {} for {}:{} to {}: {}",
                    message.kind, message.sensorType.label, message.sensorId, target, exception.getMessage());
        }
    }

    private static boolean networkUnavailable(IOException exception) {
        if (exception instanceof java.net.NoRouteToHostException) {
            return true;
        }
        String reason = String.valueOf(exception.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return reason.contains("network is unreachable") || reason.contains("network is down")
                || reason.contains("no route to host") || reason.contains("host is down")
                || reason.contains("can't assign requested address")
                || reason.contains("cannot assign requested address");
    }

    private Logger messageLogger(Message message) {
        if (logger.getName().equals("SERVER")) {
            return logger;
        }
        return log.logger(logger.getName() + ":" + message.sensorType.label + ":" + message.sensorId);
    }

    @Override
    public void close() {
        socket.close();
    }
}
