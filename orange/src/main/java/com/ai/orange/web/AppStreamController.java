package com.ai.orange.web;

import com.ai.orange.chat.ChatEvents;
import com.ai.orange.config.ApiToken;
import com.ai.orange.json.Json;
import com.fasterxml.jackson.core.JsonProcessingException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * The web app's live updates (steering-chats spec §8.3): one {@code text/event-stream} per open page
 * with the events {@code list}, {@code message}, {@code chunk} and {@code action}, each with JSON
 * {@code data}, and a comment every {@link #HEARTBEAT} so proxies keep it open. No replay: a page
 * that reconnects reads again what it shows.
 *
 * <p>{@link ChatEvents} publishes on the thread that wrote the event (a reply's chunks on its run's
 * reader), so each stream queues its events and writes them on a virtual thread of its own: a slow
 * client never holds a reply up. A stream that falls {@link #QUEUE} events behind is ended; the
 * page reconnects and reads again.
 */
@RestController
public class AppStreamController {

    private static final Logger log = LoggerFactory.getLogger(AppStreamController.class);

    static final Duration HEARTBEAT = Duration.ofSeconds(25);
    static final int QUEUE = 2_000;

    private final ChatEvents events;
    private final ApiToken apiToken;
    private final WebSessions sessions;

    public AppStreamController(ChatEvents events, ApiToken apiToken, WebSessions sessions) {
        this.events = events;
        this.apiToken = apiToken;
        this.sessions = sessions;
    }

    /**
     * A stream opened with the session cookie ends at the first heartbeat after the session did
     * (signed out, expired); one opened with the API token, or while none is configured, does not.
     */
    @GetMapping(path = "/app/api/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(HttpServletRequest request) {
        BooleanSupplier live = apiToken.allows(request) ? () -> true
                : sessions.liveness(request).orElse(() -> false);
        SseEmitter emitter = new SseEmitter(0L);  // no timeout: the heartbeat finds a client that left
        new Stream(emitter, events, live).start();
        return emitter;
    }

    /** One open page: its queue, its writer and its subscription, all ended together. */
    private static final class Stream {

        private final SseEmitter emitter;
        private final BlockingQueue<ChatEvents.ChatEvent> queue = new ArrayBlockingQueue<>(QUEUE);
        private final AutoCloseable subscription;
        private final BooleanSupplier live;
        private volatile boolean ended;
        private volatile boolean overflowed;
        private Thread writer;

        Stream(SseEmitter emitter, ChatEvents events, BooleanSupplier live) {
            this.emitter = emitter;
            this.live = live;
            this.subscription = events.subscribe(e -> {
                if (!ended && !queue.offer(e)) {
                    overflowed = true;
                    end();
                }
            });
            emitter.onCompletion(this::end);
            emitter.onTimeout(this::end);
            emitter.onError(t -> end());
        }

        void start() {
            writer = Thread.ofVirtual().name("app-stream").start(this::write);
        }

        private void write() {
            try {
                // At once, so the response starts and the page knows it is listening.
                emitter.send(SseEmitter.event().comment("connected"));
                while (!ended) {
                    ChatEvents.ChatEvent e = queue.poll(HEARTBEAT.toMillis(), TimeUnit.MILLISECONDS);
                    if (ended) break;
                    if (e == null) {
                        if (!live.getAsBoolean()) break;  // signed out or expired: the page signs in again
                        emitter.send(SseEmitter.event().comment("ping"));
                        continue;
                    }
                    Map.Entry<String, Map<String, Object>> view = AppViews.event(e);
                    String data;
                    try {
                        data = Json.mapper().writeValueAsString(view.getValue());
                    } catch (JsonProcessingException x) {
                        log.warn("app stream: a {} event could not be written: {}", view.getKey(), x.toString());
                        continue;
                    }
                    emitter.send(SseEmitter.event().name(view.getKey()).data(data));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | IllegalStateException e) {
                // The client went (or the emitter completed): nothing to tell it.
            } catch (RuntimeException e) {
                log.warn("app stream: ended: {}", e.toString());
            } finally {
                end();
                if (overflowed) log.info("app stream: a client fell {} events behind; its stream ended", QUEUE);
                try {
                    emitter.complete();
                } catch (RuntimeException ignored) {
                    // already completed
                }
            }
        }

        private void end() {
            if (ended) return;
            ended = true;
            try {
                subscription.close();
            } catch (Exception ignored) {
                // removing a subscriber does not fail
            }
            Thread w = writer;
            if (w != null && w != Thread.currentThread()) w.interrupt();
        }
    }
}
