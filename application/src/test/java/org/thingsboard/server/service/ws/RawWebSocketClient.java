// SPDX-FileCopyrightText: Copyright The Thingsboard Authors
// SPDX-License-Identifier: Apache-2.0
package org.thingsboard.server.service.ws;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Client WebSocket minimal sur socket brute.
 *
 * <p>Une bibliotheque repond d'elle-meme a la trame de fermeture et raccroche : elle ne
 * permet pas de jouer un client malveillant, qui ignore la fermeture ou ne lit plus rien.</p>
 */
class RawWebSocketClient implements AutoCloseable {

    static final int TEXT = 0x1;
    static final int CLOSE = 0x8;

    private static final int READ_TIMEOUT_MS = 2_000;
    private static final int MASK_BIT = 0x80;

    record Frame(int opcode, byte[] payload) {

        String text() {
            return new String(payload, StandardCharsets.UTF_8);
        }

        int closeCode() {
            return ByteBuffer.wrap(payload).getShort() & 0xFFFF;
        }
    }

    private final Socket socket = new Socket();
    private final DataInputStream in;

    RawWebSocketClient(int port, String token) throws IOException {
        // Petit tampon : un client qui ne lit pas bloque vite l'envoi du serveur.
        socket.setReceiveBufferSize(4096);
        socket.setSoTimeout(READ_TIMEOUT_MS);
        socket.connect(new InetSocketAddress("127.0.0.1", port), READ_TIMEOUT_MS);
        in = new DataInputStream(socket.getInputStream());
        String request = "GET /api/ws?token=" + token + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(new byte[16]) + "\r\n\r\n";
        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        String response = readHttpHeaders();
        if (!response.startsWith("HTTP/1.1 101")) {
            throw new IOException("Unexpected handshake response: " + response);
        }
    }

    void send(String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        if (payload.length > 125) {
            throw new IllegalArgumentException("Only short frames are supported");
        }
        // Masque nul : autorise par la RFC 6455, la charge reste lisible telle quelle.
        byte[] frame = ByteBuffer.allocate(6 + payload.length)
                .put((byte) (0x80 | TEXT)).put((byte) (MASK_BIT | payload.length)).putInt(0).put(payload).array();
        socket.getOutputStream().write(frame);
    }

    /** Prochaine trame, ou {@code null} si le serveur n'envoie rien pendant {@value READ_TIMEOUT_MS} ms. */
    Frame read() throws IOException {
        try {
            int opcode = in.readUnsignedByte() & 0x0F;
            long length = in.readUnsignedByte();
            if (length == 126) {
                length = in.readUnsignedShort();
            } else if (length == 127) {
                length = in.readLong();
            }
            byte[] payload = new byte[(int) length];
            in.readFully(payload);
            return new Frame(opcode, payload);
        } catch (SocketTimeoutException e) {
            return null;
        }
    }

    private String readHttpHeaders() throws IOException {
        StringBuilder headers = new StringBuilder();
        while (headers.indexOf("\r\n\r\n") < 0) {
            headers.append((char) in.readUnsignedByte());
        }
        return headers.toString();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

}
