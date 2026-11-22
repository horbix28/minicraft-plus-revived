package minicraft.network;

import minicraft.util.Logging;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A framed, bidirectional packet connection over a TCP socket.
 * <p>
 * Reading and writing happen on background threads. Incoming packets are queued and must be
 * polled from the game thread with {@link #poll()}, so all game state changes stay on the game thread.
 */
public class NetConnection {
	private static final int MAX_PACKET_SIZE = 64 * 1024 * 1024;
	private static final byte[] CLOSE_MARKER = new byte[0];

	private final Socket socket;
	private final DataInputStream in;
	private final DataOutputStream out;

	private final LinkedBlockingQueue<byte[]> outQueue = new LinkedBlockingQueue<>();
	private final ConcurrentLinkedQueue<Packet> inQueue = new ConcurrentLinkedQueue<>();

	private volatile boolean closed = false;
	private volatile String closeReason = null;

	public NetConnection(Socket socket) throws IOException {
		this.socket = socket;
		socket.setTcpNoDelay(true);
		in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 65536));
		out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 65536));
	}

	public void start() {
		Thread reader = new Thread(this::readLoop, "Minicraft Net Reader " + getAddress());
		reader.setDaemon(true);
		reader.start();
		Thread writer = new Thread(this::writeLoop, "Minicraft Net Writer " + getAddress());
		writer.setDaemon(true);
		writer.start();
	}

	public String getAddress() {
		return socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
	}

	private void readLoop() {
		try {
			while (!closed) {
				int len = in.readInt();
				if (len < 1 || len > MAX_PACKET_SIZE)
					throw new IOException("Invalid packet length " + len);
				byte type = in.readByte();
				byte[] payload = new byte[len - 1];
				in.readFully(payload);
				inQueue.add(new Packet(type, payload));
			}
		} catch (IOException e) {
			if (!closed) {
				Logging.NETWORK.debug("Connection {} read ended: {}", getAddress(), e.getMessage());
				close("minicraft.network.connection_lost");
			}
		}
	}

	private void writeLoop() {
		try {
			while (true) {
				byte[] data = outQueue.poll(1, TimeUnit.SECONDS);
				if (data == null) {
					if (closed) break;
					continue;
				}
				if (data == CLOSE_MARKER) break;
				out.writeInt(data.length);
				out.write(data);
				if (outQueue.isEmpty()) out.flush();
			}
			out.flush();
		} catch (IOException | InterruptedException e) {
			if (!closed) {
				Logging.NETWORK.debug("Connection {} write ended: {}", getAddress(), e.getMessage());
				close("minicraft.network.connection_lost");
			}
		}
		try {
			socket.close();
		} catch (IOException ignored) {
		}
	}

	public void send(Packet.Builder builder) {
		if (closed) return;
		byte[] payload = builder.toBytes();
		byte[] data = new byte[payload.length + 1];
		data[0] = builder.type;
		System.arraycopy(payload, 0, data, 1, payload.length);
		outQueue.add(data);
	}

	public Packet poll() {
		return inQueue.poll();
	}

	/**
	 * Closes the connection after the already queued packets were sent.
	 */
	public void close(String reason) {
		if (closed) return;
		closeReason = reason;
		closed = true;
		outQueue.add(CLOSE_MARKER);
		// Make sure a stuck read doesn't keep the socket open forever.
		Thread closer = new Thread(() -> {
			try {
				Thread.sleep(2000);
				socket.close();
			} catch (InterruptedException | IOException ignored) {
			}
		}, "Minicraft Net Closer");
		closer.setDaemon(true);
		closer.start();
	}

	public boolean isClosed() {
		return closed;
	}

	public String getCloseReason() {
		return closeReason;
	}
}
