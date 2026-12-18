package dev.modpack.bridge.llm;

/** Картинка в вопросе (скриншот из Telegram). */
public record LlmImage(byte[] data, String mediaType) {
	public LlmImage {
		if (mediaType == null || mediaType.isBlank()) {
			mediaType = "image/jpeg";
		}
	}
}
