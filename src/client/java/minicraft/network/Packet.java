package minicraft.network;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * A single network packet: a type id and a binary payload.
 * <p>
 * Packets are framed on the wire as {@code [int length][byte type][payload...]}, where length covers type and payload.
 */
public class Packet {

	/** Bumped whenever the wire format changes incompatibly. */
	public static final int PROTOCOL_VERSION = 1;

	// Client -> Server
	public static final byte HELLO = 1;
	public static final byte C_STATE = 2;
	public static final byte C_ACTION = 3;
	public static final byte C_DROP = 4;
	public static final byte C_CHEST_SET = 5;
	public static final byte C_SIGN_SET = 6;
	public static final byte C_DEATH = 7;
	public static final byte C_RESPAWN = 8;
	public static final byte C_PLAYER_DATA = 9;
	public static final byte C_TOUCH = 10;

	// Server -> Client
	public static final byte WELCOME = 20;
	public static final byte REJECT = 21;
	public static final byte TILE = 22;
	public static final byte ENTITY_ADD = 23;
	public static final byte PLAYER_ADD = 24;
	public static final byte ENTITY_REMOVE = 25;
	public static final byte ENTITY_STATE = 26;
	public static final byte CLEAR_ENTITIES = 27;
	public static final byte TIME = 28;
	public static final byte HURT = 29;
	public static final byte GIVE_ITEM = 30;
	public static final byte ACTION_RESULT = 31;
	public static final byte NOTIFY = 32;
	public static final byte CHEST_CONTENT = 33;
	public static final byte SIGN_UPDATE = 34;
	public static final byte SOUND = 35;
	public static final byte OPEN_SIGN = 36;
	public static final byte DISCONNECT = 37;
	public static final byte ACHIEVEMENT = 38;
	public static final byte STAMINA = 39;

	public final byte type;
	private final byte[] payload;

	public Packet(byte type, byte[] payload) {
		this.type = type;
		this.payload = payload;
	}

	public DataInputStream reader() {
		return new DataInputStream(new ByteArrayInputStream(payload));
	}

	public int size() {
		return payload.length;
	}

	/**
	 * Convenience builder for packet payloads.
	 */
	public static class Builder extends DataOutputStream {
		public final byte type;

		public Builder(byte type) {
			super(new ByteArrayOutputStream());
			this.type = type;
		}

		public byte[] toBytes() {
			try {
				flush();
			} catch (IOException ignored) {
			}
			return ((ByteArrayOutputStream) out).toByteArray();
		}

		/** Writes a string that may be longer than 64KiB, or null. */
		public void writeLongString(String s) throws IOException {
			if (s == null) {
				writeInt(-1);
				return;
			}
			byte[] bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
			writeInt(bytes.length);
			write(bytes);
		}

		public void writeBlob(byte[] data) throws IOException {
			writeInt(data.length);
			write(data);
		}
	}

	public static String readLongString(DataInputStream in) throws IOException {
		int len = in.readInt();
		if (len < 0) return null;
		byte[] bytes = new byte[len];
		in.readFully(bytes);
		return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
	}

	public static byte[] readBlob(DataInputStream in) throws IOException {
		int len = in.readInt();
		byte[] bytes = new byte[len];
		in.readFully(bytes);
		return bytes;
	}

	public static byte[] compress(byte[] data) {
		Deflater deflater = new Deflater(Deflater.BEST_SPEED);
		deflater.setInput(data);
		deflater.finish();
		ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, data.length / 4));
		byte[] buf = new byte[8192];
		while (!deflater.finished()) {
			int n = deflater.deflate(buf);
			out.write(buf, 0, n);
		}
		deflater.end();
		return out.toByteArray();
	}

	public static byte[] decompress(byte[] data, int expectedLength) throws IOException {
		Inflater inflater = new Inflater();
		inflater.setInput(data);
		byte[] result = new byte[expectedLength];
		try {
			int off = 0;
			while (off < expectedLength && !inflater.finished()) {
				int n = inflater.inflate(result, off, expectedLength - off);
				if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break;
				off += n;
			}
		} catch (DataFormatException e) {
			throw new IOException("Corrupt compressed data", e);
		} finally {
			inflater.end();
		}
		return result;
	}
}
