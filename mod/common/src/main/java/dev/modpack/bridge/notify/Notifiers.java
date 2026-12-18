package dev.modpack.bridge.notify;

import dev.modpack.bridge.BridgeConfig;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Все включённые каналы уведомлений: фильтр по config.events — здесь, один на всех. */
public final class Notifiers {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/notify");

	private final List<Notifier> all;
	private final BridgeConfig.Events flags;

	public Notifiers(List<Notifier> all, BridgeConfig.Events flags) {
		this.all = List.copyOf(all);
		this.flags = flags;
	}

	public boolean isEmpty() {
		return all.isEmpty();
	}

	/** «Telegram, Discord» или «выключены». */
	public String describe() {
		if (all.isEmpty()) {
			return "выключены";
		}
		List<String> names = new ArrayList<>();
		for (Notifier n : all) {
			names.add(n.name());
		}
		return String.join(", ", names);
	}

	public void start() {
		for (Notifier n : all) {
			try {
				n.start();
			} catch (RuntimeException e) {
				LOG.error("{}: не удалось запустить", n.name(), e);
			}
		}
	}

	public void stop() {
		for (Notifier n : all) {
			try {
				n.stop();
			} catch (RuntimeException e) {
				LOG.error("{}: ошибка при остановке", n.name(), e);
			}
		}
	}

	/** Событие сервера во все каналы; публикуется, если включено в config.events, для статуса учитывается всегда. */
	public void publish(ServerEvent event) {
		boolean announce = flags.allows(event.kind());
		for (Notifier n : all) {
			try {
				n.onEvent(event, announce);
			} catch (RuntimeException e) {
				LOG.error("{}: ошибка обработки события {}", n.name(), event.kind(), e);
			}
		}
	}

	public void mirrorGameQuestion(String player, String question, String answer, String sessionId) {
		for (Notifier n : all) {
			try {
				n.mirrorGameQuestion(player, question, answer, sessionId);
			} catch (RuntimeException e) {
				LOG.error("{}: не удалось отправить копию вопроса из игры", n.name(), e);
			}
		}
	}
}
