package org.espressh.runtime.frontend;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Binary multiplexed frame codec matching {@code org.awterm.AWTermProtocol} byte-for-byte.
 * Pure JDK; zero third-party dependencies.
 */
final class AwtermFrameCodec {
  static final int PROTOCOL_VERSION = 1;
  static final int TOKEN_BYTES = 32;
  static final int MAX_FRAME_PAYLOAD = 65_536;

  static final byte HELLO = 1;
  static final byte HELLO_OK = 2;
  static final byte OPEN_WINDOW = 3;
  static final byte PTY_OUT = 4;
  static final byte PTY_IN = 5;
  static final byte INTERRUPT = 6;
  static final byte RESIZE = 7;
  static final byte REQUEST_CLOSE = 8;
  static final byte CLOSE_TOKEN = 9;
  static final byte DECIDE_CLOSE = 10;
  static final byte DECIDE_ACK = 11;
  static final byte CLOSE_SESSION = 12;

  record Frame(byte type, long sessionId, byte[] payload) {}

  private AwtermFrameCodec() {}

  static void writeFrame(DataOutputStream out, byte type, long sessionId, byte[] payload)
      throws IOException {
    int len = payload == null ? 0 : payload.length;
    if (len > MAX_FRAME_PAYLOAD) {
      throw new IOException("Frame payload exceeds maximum size: " + len);
    }
    synchronized (out) {
      out.writeByte(type);
      out.writeLong(sessionId);
      out.writeInt(len);
      if (len > 0) {
        out.write(payload, 0, len);
      }
      out.flush();
    }
  }

  static Frame readFrame(DataInputStream in) throws IOException {
    byte type = in.readByte();
    long sessionId = in.readLong();
    int len = in.readInt();
    if (len < 0 || len > MAX_FRAME_PAYLOAD) {
      throw new IOException("Invalid frame payload length: " + len);
    }
    byte[] payload = len == 0 ? new byte[0] : in.readNBytes(len);
    if (payload.length != len) {
      throw new IOException("Truncated frame payload: expected " + len + ", got " + payload.length);
    }
    return new Frame(type, sessionId, payload);
  }

  static byte[] encodeOpenWindow(int cols, int rows, String title) {
    byte[] titleBytes =
        (title == null || title.isBlank() ? "AWTerm" : title).getBytes(StandardCharsets.UTF_8);
    byte[] payload = new byte[8 + titleBytes.length];
    putInt(payload, 0, cols);
    putInt(payload, 4, rows);
    System.arraycopy(titleBytes, 0, payload, 8, titleBytes.length);
    return payload;
  }

  static byte[] encodeLong(long value) {
    byte[] payload = new byte[8];
    putLong(payload, 0, value);
    return payload;
  }

  static byte[] encodeDecideAck(boolean ok, String message) {
    byte[] msg = (message == null ? "" : message).getBytes(StandardCharsets.UTF_8);
    byte[] payload = new byte[1 + msg.length];
    payload[0] = (byte) (ok ? 1 : 0);
    System.arraycopy(msg, 0, payload, 1, msg.length);
    return payload;
  }

  static int getInt(byte[] buf, int off) {
    return ((buf[off] & 0xFF) << 24)
        | ((buf[off + 1] & 0xFF) << 16)
        | ((buf[off + 2] & 0xFF) << 8)
        | (buf[off + 3] & 0xFF);
  }

  static long getLong(byte[] buf, int off) {
    return (((long) getInt(buf, off)) << 32) | (getInt(buf, off + 4) & 0xFFFFFFFFL);
  }

  private static void putInt(byte[] buf, int off, int value) {
    buf[off] = (byte) (value >>> 24);
    buf[off + 1] = (byte) (value >>> 16);
    buf[off + 2] = (byte) (value >>> 8);
    buf[off + 3] = (byte) value;
  }

  private static void putLong(byte[] buf, int off, long value) {
    putInt(buf, off, (int) (value >>> 32));
    putInt(buf, off + 4, (int) value);
  }
}
