package dev.modpack.bridge;

import dev.modpack.bridge.ChatMarkup.Span;
import java.util.Optional;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Сообщения мода в игровом чате. */
public final class GameText {
	private static final int MAX_TG_TEXT = 256;
	/** Ответ длиннее этого — в чате превью и кнопка «открыть ответ» (книга). */
	static final int LONG_CHARS = 450;
	static final int LONG_LINES = 8;
	static final int PREVIEW_CHARS = 280;

	private GameText() {
	}

	public static MutableComponent aiPrefix() {
		return Component.literal("[ИИ] ").withStyle(ChatFormatting.GOLD);
	}

	public static Component question(String player, String question) {
		return aiPrefix()
				.append(Component.literal(player + " спрашивает: ").withStyle(ChatFormatting.GRAY))
				.append(Component.literal(question).withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC));
	}

	public static Component aiNotice(String text) {
		return aiPrefix().append(Component.literal(text).withStyle(ChatFormatting.GRAY));
	}

	public static Component answer(String markdown, String id) {
		MutableComponent out = aiPrefix();
		boolean isLong = isLong(markdown);
		for (Span span : ChatMarkup.parse(isLong ? preview(markdown) : markdown)) {
			out.append(span(span));
		}
		if (isLong && id != null && !id.isEmpty()) {
			out.append(Component.literal("\n[📖 открыть ответ]").withStyle(Style.EMPTY
					.withColor(ChatFormatting.GOLD)
					.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/ai book " + id))
					.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
							Component.literal("Полный ответ в виде книги")))));
		}
		if (id != null && !id.isEmpty()) {
			// Аналог reply: подставляет в чат команду, продолжающую именно этот разговор.
			out.append(Component.literal("  [↩ уточнить]").withStyle(Style.EMPTY
					.withColor(ChatFormatting.DARK_AQUA)
					.withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/ai re " + id + " "))
					.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
							Component.literal("Продолжить этот разговор: допиши вопрос и отправь")))));
		}
		return out;
	}

	/** Длинный ответ: в чате — превью и кнопка книги. */
	static boolean isLong(String markdown) {
		return markdown.length() > LONG_CHARS || markdown.strip().split("\n").length > LONG_LINES;
	}

	/** Начало ответа для чата: целые абзацы/строки, пока влезают в PREVIEW_CHARS. */
	static String preview(String markdown) {
		StringBuilder out = new StringBuilder();
		for (String line : markdown.strip().split("\n")) {
			if (out.length() > 0 && out.length() + line.length() > PREVIEW_CHARS) {
				break;
			}
			out.append(line).append('\n');
			if (out.length() >= PREVIEW_CHARS) {
				break;
			}
		}
		String text = out.toString().strip();
		return text.length() > PREVIEW_CHARS ? text.substring(0, PREVIEW_CHARS) + "…" : text + "\n…";
	}

	/** Страница книги: тот же markdown, без префикса [ИИ]. */
	public static MutableComponent page(String markdown) {
		MutableComponent out = Component.empty();
		for (Span span : ChatMarkup.parse(markdown)) {
			out.append(span(span));
		}
		return out;
	}

	public static Component telegram(String from, String text) {
		return remote("[TG] ", ChatFormatting.AQUA, from, text);
	}

	public static Component discord(String from, String text) {
		return remote("[DS] ", ChatFormatting.BLUE, from, text);
	}

	/** Сообщение из мессенджера в игровом чате: метка источника, имя, текст (длинный — обрезается). */
	private static Component remote(String tag, ChatFormatting tagColor, String from, String text) {
		String clipped = text.length() > MAX_TG_TEXT ? text.substring(0, MAX_TG_TEXT) + "…" : text;
		return Component.literal(tag).withStyle(tagColor)
				.append(Component.literal(from).withStyle(ChatFormatting.YELLOW))
				.append(Component.literal(": " + clipped).withStyle(ChatFormatting.WHITE));
	}

	private static MutableComponent span(Span span) {
		MutableComponent part;
		if (span.itemId() != null) {
			part = item(span.itemId());
		} else if (span.link() != null) {
			part = Component.literal(span.text()).withStyle(Style.EMPTY
					.withColor(ChatFormatting.BLUE)
					.withUnderlined(true)
					.withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, span.link()))
					.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(span.link()))));
		} else if (span.code()) {
			part = Component.literal(span.text()).withStyle(Style.EMPTY
					.withColor(ChatFormatting.GRAY)
					.withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, span.text()))
					.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Скопировать"))));
		} else {
			part = Component.literal(span.text());
		}
		if (span.bold()) {
			part.withStyle(ChatFormatting.BOLD);
		}
		if (span.italic()) {
			part.withStyle(ChatFormatting.ITALIC);
		}
		return part;
	}

	/** Название предмета (переводится на клиенте) с его тултипом при наведении; неизвестный id — серым текстом. */
	private static MutableComponent item(String id) {
		Optional<Item> item = Optional.ofNullable(ResourceLocation.tryParse(id)).flatMap(BuiltInRegistries.ITEM::getOptional);
		if (item.isEmpty() || item.get() == Items.AIR) {
			return Component.literal(id).withStyle(ChatFormatting.GRAY);
		}
		ItemStack stack = new ItemStack(item.get());
		// Ключ перевода, а не getHoverName(): название подставит клиент на своём языке, а код мода не вызывается.
		Component name = Component.translatable(Safe.translationKey(item.get()));
		return Component.literal("[").append(name).append("]").withStyle(Style.EMPTY
				.withColor(ChatFormatting.AQUA)
				.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_ITEM, new HoverEvent.ItemStackInfo(stack))));
	}
}
