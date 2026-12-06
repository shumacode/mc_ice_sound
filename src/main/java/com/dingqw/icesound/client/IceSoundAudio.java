package com.dingqw.icesound.client;

import com.dingqw.icesound.Ice_sound;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.resource.ResourcePackManager;
import net.minecraft.resource.ResourcePackProfile;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 自定义音频：把用户选的音频放进一个运行时资源包，覆盖 assets/ice_sound/sounds/ice_ice_ice.ogg。
 * <p>
 * Minecraft 的声音引擎只解码 Ogg Vorbis，所以非 .ogg 的音源（mp3 / wav / flac / m4a …）
 * 会用系统里的 ffmpeg 自动转码。文件选择用 LWJGL 的 TinyFileDialogs（原生对话框）；
 * 不能用 java.awt：Minecraft 启动时带 {@code -Djava.awt.headless=true}。
 */
public final class IceSoundAudio {
	/** 资源包文件夹名，同时也是 options.txt 里记录的包 id。 */
	public static final String PACK_ID = "ice_sound_custom";

	private static final long MAX_MILLIS = 5000L;
	private static final long MAX_BYTES = 32L * 1024L * 1024L;
	/** 1.21.1 的资源包格式。 */
	private static final int PACK_FORMAT = 34;
	/** 文件选择框里列出的扩展名。 */
	private static final String[] AUDIO_FILTERS = {"*.ogg", "*.mp3", "*.wav", "*.flac", "*.m4a", "*.aac", "*.opus"};

	private static String ffmpegPath;
	private static boolean ffmpegSearched;

	private IceSoundAudio() {
	}

	/**
	 * 校验并安装音频文件（会做磁盘 IO / 可能调用 ffmpeg，请在后台线程调用）。
	 *
	 * @return 给界面显示的结果文本
	 */
	public static String install(Path source) {
		Path tempOgg = null;
		try {
			if (!Files.isRegularFile(source)) {
				return "找不到文件";
			}
			String name = source.getFileName().toString();
			String lower = name.toLowerCase(Locale.ROOT);
			if (Files.size(source) > MAX_BYTES) {
				return "文件太大（上限 32 MB）";
			}

			Path oggSource = source;
			String convertedNote = "";
			if (!lower.endsWith(".ogg")) {
				String ffmpeg = findFfmpeg();
				if (ffmpeg == null) {
					return "没找到 ffmpeg，无法转码；请手动转成 .ogg 后选择";
				}
				Files.createDirectories(packDir());
				tempOgg = packDir().resolve("converting.ogg");
				Files.deleteIfExists(tempOgg);
				String error = convertToOgg(ffmpeg, source, tempOgg);
				if (error != null) {
					return error;
				}
				oggSource = tempOgg;
				convertedNote = "（已从 " + lower.substring(lower.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT) + " 转码）";
			}

			byte[] data = Files.readAllBytes(oggSource);
			long millis = durationMillis(data);
			if (millis <= 0) {
				return "转换结果不是有效的 Ogg Vorbis";
			}
			if (millis > MAX_MILLIS) {
				if (millis >= 5900L) {
					return "音频超过 5 秒上限";
				}
				return String.format(Locale.ROOT, "音频 %.2f 秒，超过 5 秒上限", millis / 1000.0);
			}

			Path packDir = packDir();
			Path soundDir = packDir.resolve("assets").resolve("ice_sound").resolve("sounds");
			Files.createDirectories(soundDir);
			Files.writeString(packDir.resolve("pack.mcmeta"),
					"{\"pack\":{\"pack_format\":" + PACK_FORMAT + ",\"description\":\"ice_sound custom audio\"}}\n",
					StandardCharsets.UTF_8);
			Files.write(soundDir.resolve("ice_ice_ice.ogg"), data);

			String display = String.format(Locale.ROOT, "已应用 %s（%.2f 秒）%s", name, millis / 1000.0, convertedNote);
			Ice_sound.LOGGER.info("[ice_sound] {}", display);
			return display;
		} catch (Exception e) {
			Ice_sound.LOGGER.warn("[ice_sound] 安装自定义音频失败", e);
			return "安装失败：" + e.getMessage();
		} finally {
			if (tempOgg != null) {
				try {
					Files.deleteIfExists(tempOgg);
				} catch (Exception ignored) {
					// 忽略
				}
			}
		}
	}

	/** 用 ffmpeg 转成 44.1kHz 的 Ogg Vorbis（时长截到 6 秒，超过 5 秒后面会判定为超限）。 */
	private static String convertToOgg(String ffmpeg, Path source, Path target) {
		// 主路径：libvorbis，单声道（Minecraft 对单声道声音才做 3D 定位）
		String error = runFfmpeg(ffmpeg, source, target, "libvorbis", 1);
		if (error != null) {
			// 有些 ffmpeg 构建不带 libvorbis，退回内置编码器；它只支持双声道
			String fallback = runFfmpeg(ffmpeg, source, target, "vorbis", 2);
			if (fallback != null) {
				return "转码失败：" + error;
			}
		}
		if (!Files.isRegularFile(target)) {
			return "转码没有产出文件";
		}
		return null;
	}

	private static String runFfmpeg(String ffmpeg, Path source, Path target, String codec, int channels) {
		List<String> command = new ArrayList<>();
		command.add(ffmpeg);
		command.add("-y");
		command.add("-hide_banner");
		command.add("-loglevel");
		command.add("error");
		command.add("-i");
		command.add(source.toString());
		command.add("-t");
		command.add("6");
		command.add("-c:a");
		command.add(codec);
		if ("libvorbis".equals(codec)) {
			command.add("-q:a");
			command.add("5");
		} else {
			command.add("-strict");
			command.add("experimental");
		}
		command.add("-ar");
		command.add("44100");
		command.add("-ac");
		command.add(Integer.toString(channels));
		command.add(target.toString());

		Process process = null;
		try {
			process = new ProcessBuilder(command)
					.redirectErrorStream(true)
					.redirectOutput(ProcessBuilder.Redirect.DISCARD)
					.start();
			if (!process.waitFor(120, TimeUnit.SECONDS)) {
				return "转码超时";
			}
			return process.exitValue() == 0 ? null : "ffmpeg 退出码 " + process.exitValue();
		} catch (Exception e) {
			return e.getMessage();
		} finally {
			if (process != null && process.isAlive()) {
				process.destroyForcibly();
			}
		}
	}

	/** 找系统里的 ffmpeg（先 PATH，再几个常见位置），结果缓存。 */
	private static synchronized String findFfmpeg() {
		if (ffmpegSearched) {
			return ffmpegPath;
		}
		ffmpegSearched = true;
		boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
		String exeName = windows ? "ffmpeg.exe" : "ffmpeg";

		List<String> candidates = new ArrayList<>();
		String pathEnv = System.getenv("PATH");
		if (pathEnv != null) {
			for (String dir : pathEnv.split(File.pathSeparator)) {
				if (!dir.isBlank()) {
					candidates.add(dir + File.separator + exeName);
				}
			}
		}
		if (windows) {
			candidates.add("C:\\ffmpeg\\bin\\ffmpeg.exe");
			candidates.add("D:\\ffmpeg\\bin\\ffmpeg.exe");
			candidates.add("E:\\ffmpeg\\bin\\ffmpeg.exe");
			String localAppData = System.getenv("LOCALAPPDATA");
			if (localAppData != null) {
				candidates.add(localAppData + "\\Microsoft\\WinGet\\Links\\ffmpeg.exe");
			}
		} else {
			candidates.add("/usr/bin/ffmpeg");
			candidates.add("/usr/local/bin/ffmpeg");
		}

		for (String candidate : candidates) {
			if (!Files.isExecutable(Paths.get(candidate))) {
				continue;
			}
			Process process = null;
			try {
				process = new ProcessBuilder(candidate, "-version")
						.redirectErrorStream(true)
						.redirectOutput(ProcessBuilder.Redirect.DISCARD)
						.start();
				if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) {
					ffmpegPath = candidate;
					Ice_sound.LOGGER.info("[ice_sound] 使用 ffmpeg: {}", candidate);
					return candidate;
				}
			} catch (Exception ignored) {
				// 继续尝试下一个
			} finally {
				if (process != null && process.isAlive()) {
					process.destroyForcibly();
				}
			}
		}
		Ice_sound.LOGGER.warn("[ice_sound] 没有找到可用的 ffmpeg，MP3 等格式无法自动转码");
		return null;
	}

	/**
	 * 让资源包管理器发现并启用我们的包，然后重载资源（必须在客户端线程调用）。
	 *
	 * @return null 表示成功，否则是给界面显示的错误说明
	 */
	public static String enableAndReload(MinecraftClient client) {
		try {
			ResourcePackManager manager = client.getResourcePackManager();
			manager.scanPacks();

			String profileId = findProfileId(manager);
			if (profileId == null) {
				Ice_sound.LOGGER.warn("[ice_sound] 资源包 {} 未被识别；当前可用: {}", PACK_ID, availableIds(manager));
				return "资源包未被游戏识别（见日志）";
			}

			List<String> enabled = new ArrayList<>(client.options.resourcePacks);
			if (!enabled.contains(profileId)) {
				enabled.add(profileId);
				client.options.resourcePacks = enabled;
			}
			manager.setEnabledProfiles(enabled);
			client.options.write();
			client.reloadResources();
			Ice_sound.LOGGER.info("[ice_sound] 已启用资源包 {} 并重载资源", profileId);
			return null;
		} catch (Exception e) {
			Ice_sound.LOGGER.warn("[ice_sound] 启用自定义音频资源包失败", e);
			return "启用资源包失败：" + e.getMessage();
		}
	}

	/**
	 * 取消自定义音频：把资源包从启用列表里移除、重载资源，然后删掉资源包目录。
	 *
	 * @return null 表示成功，否则是给界面显示的错误说明
	 */
	public static String remove(MinecraftClient client) {
		try {
			ResourcePackManager manager = client.getResourcePackManager();
			List<String> enabled = new ArrayList<>(client.options.resourcePacks);
			boolean wasEnabled = enabled.removeIf(id -> id.equals(PACK_ID) || id.endsWith("/" + PACK_ID));

			client.options.resourcePacks = enabled;
			manager.setEnabledProfiles(enabled);
			client.options.write();

			if (wasEnabled) {
				// 等重载完成再删文件，避免资源包还在被读取时删不掉
				client.reloadResources().whenComplete((result, throwable) -> {
					Thread cleaner = new Thread(IceSoundAudio::deletePackDir, "ice_sound-cleanup");
					cleaner.setDaemon(true);
					cleaner.start();
				});
			} else {
				deletePackDir();
			}
			Ice_sound.LOGGER.info("[ice_sound] 已取消自定义音频（原先启用: {}）", wasEnabled);
			return null;
		} catch (Exception e) {
			Ice_sound.LOGGER.warn("[ice_sound] 取消自定义音频失败", e);
			return "取消失败：" + e.getMessage();
		}
	}

	/** 删除资源包目录（静默失败，只记日志）。 */
	private static void deletePackDir() {
		Path dir = packDir();
		if (!Files.isDirectory(dir)) {
			return;
		}
		try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
			walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
				try {
					Files.deleteIfExists(path);
				} catch (Exception ignored) {
					// 单个文件删不掉不阻断其它
				}
			});
			Ice_sound.LOGGER.info("[ice_sound] 已删除资源包目录 {}", dir);
		} catch (Exception e) {
			Ice_sound.LOGGER.warn("[ice_sound] 删除资源包目录失败: {}", e.toString());
		}
	}

	/**
	 * resourcepacks 目录里的包，在启用列表中的 id 形如 {@code file/<名字>}（zip 和文件夹都一样），
	 * 并不是文件夹名本身，所以这里按几种可能的形式查找。
	 */
	private static String findProfileId(ResourcePackManager manager) {
		for (String candidate : new String[]{"file/" + PACK_ID, PACK_ID}) {
			if (manager.hasProfile(candidate)) {
				return candidate;
			}
		}
		for (ResourcePackProfile profile : manager.getProfiles()) {
			String id = profile.getId();
			if (id.equals(PACK_ID) || id.endsWith("/" + PACK_ID)) {
				return id;
			}
		}
		return null;
	}

	private static List<String> availableIds(ResourcePackManager manager) {
		List<String> ids = new ArrayList<>();
		for (ResourcePackProfile profile : manager.getProfiles()) {
			ids.add(profile.getId());
		}
		return ids;
	}

	public static Path packDir() {
		return FabricLoader.getInstance().getGameDir().resolve("resourcepacks").resolve(PACK_ID);
	}

	/** 自定义音频文件当前是否存在。 */
	public static boolean hasCustomAudio() {
		return Files.isRegularFile(packDir().resolve("assets").resolve("ice_sound").resolve("sounds").resolve("ice_ice_ice.ogg"));
	}

	/** 打开系统文件选择框（原生对话框，会阻塞调用线程，请放到后台线程）。返回 null 表示取消。 */
	public static Path pickFileBlocking() {
		String result;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			PointerBuffer filters = stack.mallocPointer(AUDIO_FILTERS.length);
			for (String pattern : AUDIO_FILTERS) {
				filters.put(stack.UTF8(pattern));
			}
			filters.flip();
			result = TinyFileDialogs.tinyfd_openFileDialog(
					"选择音频文件（≤5 秒）", null, filters, "音频文件", false);
		}
		if (result == null || result.isBlank()) {
			return null;
		}
		return Paths.get(result);
	}

	/**
	 * 从 Ogg Vorbis 数据里计算时长：采样率取 Vorbis 标识头，样本数取最后一个页的 granule position。
	 *
	 * @return 毫秒数，无法识别时返回 -1
	 */
	static long durationMillis(byte[] data) {
		if (data.length < 64) {
			return -1;
		}
		for (int i = 0; i < 4; i++) {
			if (data[i] != "OggS".charAt(i)) {
				return -1;
			}
		}
		int segments = data[26] & 0xFF;
		int packet = 27 + segments;
		if (packet + 16 > data.length || data[packet] != 0x01) {
			return -1;
		}
		if (!(data[packet + 1] == 'v' && data[packet + 2] == 'o' && data[packet + 3] == 'r'
				&& data[packet + 4] == 'b' && data[packet + 5] == 'i' && data[packet + 6] == 's')) {
			return -1;
		}
		int sampleRate = (data[packet + 12] & 0xFF)
				| ((data[packet + 13] & 0xFF) << 8)
				| ((data[packet + 14] & 0xFF) << 16)
				| ((data[packet + 15] & 0xFF) << 24);
		if (sampleRate <= 0) {
			return -1;
		}

		int last = lastPageOffset(data);
		if (last < 0) {
			return -1;
		}
		long granule = 0L;
		for (int i = 0; i < 8; i++) {
			granule |= (long) (data[last + 6 + i] & 0xFF) << (8 * i);
		}
		if (granule <= 0) {
			return -1;
		}
		return granule * 1000L / sampleRate;
	}

	private static int lastPageOffset(byte[] data) {
		for (int i = data.length - 27; i >= 0; i--) {
			if (data[i] == 'O' && data[i + 1] == 'g' && data[i + 2] == 'g' && data[i + 3] == 'S') {
				return i;
			}
		}
		return -1;
	}
}
