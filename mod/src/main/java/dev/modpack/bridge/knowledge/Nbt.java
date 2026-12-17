package dev.modpack.bridge.knowledge;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Минимальный читатель бинарного NBT (файлы world/data/*.dat), чтобы не зависеть от классов Minecraft
 * и читать прогресс квестов в тестах и вне серверного потока. Compound → LinkedHashMap, List → ArrayList,
 * массивы → byte[]/int[]/long[], остальное — обёртки чисел и String.
 */
public final class Nbt {
	private static final int MAX_DEPTH = 64;

	private Nbt() {
	}

	/** Распаковывает gzip, если данные им сжаты (по сигнатуре 1f 8b), иначе возвращает как есть. */
	public static byte[] gunzipIfNeeded(byte[] raw) throws IOException {
		if (raw.length < 2 || (raw[0] & 0xff) != 0x1f || (raw[1] & 0xff) != 0x8b) {
			return raw;
		}
		try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(raw))) {
			return in.readAllBytes();
		}
	}

	/** Корневой compound файла (сжатого или нет). */
	public static Map<String, Object> read(Path file) throws IOException {
		return read(Files.readAllBytes(file));
	}

	@SuppressWarnings("unchecked")
	public static Map<String, Object> read(byte[] raw) throws IOException {
		DataInputStream in = new DataInputStream(new ByteArrayInputStream(gunzipIfNeeded(raw)));
		int type = in.readUnsignedByte();
		if (type != 10) {
			throw new IOException("NBT: корень не compound (тег " + type + ")");
		}
		in.readUTF(); // имя корня
		return (Map<String, Object>) value(in, 10, 0);
	}

	private static Object value(DataInputStream in, int type, int depth) throws IOException {
		if (depth > MAX_DEPTH) {
			throw new IOException("NBT: слишком глубокая вложенность");
		}
		switch (type) {
			case 1:
				return in.readByte();
			case 2:
				return in.readShort();
			case 3:
				return in.readInt();
			case 4:
				return in.readLong();
			case 5:
				return in.readFloat();
			case 6:
				return in.readDouble();
			case 7: {
				byte[] bytes = new byte[length(in)];
				in.readFully(bytes);
				return bytes;
			}
			case 8:
				return in.readUTF();
			case 9: {
				int elementType = in.readUnsignedByte();
				int n = length(in);
				List<Object> list = new ArrayList<>(Math.min(n, 1 << 16));
				for (int i = 0; i < n; i++) {
					list.add(value(in, elementType, depth + 1));
				}
				return list;
			}
			case 10: {
				Map<String, Object> map = new LinkedHashMap<>();
				for (;;) {
					int elementType = in.readUnsignedByte();
					if (elementType == 0) {
						return map;
					}
					String name = in.readUTF();
					map.put(name, value(in, elementType, depth + 1));
				}
			}
			case 11: {
				int[] ints = new int[length(in)];
				for (int i = 0; i < ints.length; i++) {
					ints[i] = in.readInt();
				}
				return ints;
			}
			case 12: {
				long[] longs = new long[length(in)];
				for (int i = 0; i < longs.length; i++) {
					longs[i] = in.readLong();
				}
				return longs;
			}
			default:
				throw new IOException("NBT: неизвестный тег " + type);
		}
	}

	private static int length(DataInputStream in) throws IOException {
		int n = in.readInt();
		if (n < 0) {
			throw new IOException("NBT: отрицательная длина");
		}
		return n;
	}
}
