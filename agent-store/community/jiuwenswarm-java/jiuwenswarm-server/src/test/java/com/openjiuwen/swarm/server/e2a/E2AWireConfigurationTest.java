package com.openjiuwen.swarm.server.e2a;

import static org.assertj.core.api.Assertions.assertThat;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistration;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.sockjs.SockJsService;
import org.springframework.web.socket.config.annotation.SockJsServiceRegistration;

class E2AWireConfigurationTest {
    @TempDir
    java.nio.file.Path temporaryDirectory;

    @Test
    void createsLazyHandlerAndRegistersCanonicalEndpoint() {
        E2AWireHandler handler = new E2AWireHandler(provider(null), provider(null), provider(null));
        ObjectProvider<E2AWireHandler> handlerProvider = provider(handler);
        E2AWireConfiguration configuration = new E2AWireConfiguration(handlerProvider);
        E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(
                provider((ServeOrchestrator) null), provider((AgentReadiness) null),
                new FileSessionStore(temporaryDirectory));
        assertThat(configuration.e2aWireHandler(provider(null), provider(null), provider(null), dispatcher,
                provider((java.util.concurrent.ExecutorService) null))).isNotNull();

        RecordingRegistration registration = new RecordingRegistration();
        WebSocketHandlerRegistry registry = (registeredHandler, paths) -> {
            registration.handler = registeredHandler;
            registration.paths = paths;
            return registration;
        };

        configuration.registerWebSocketHandlers(registry);

        assertThat(registration.handler).isSameAs(handler);
        assertThat(registration.paths).containsExactly(E2AWireConfiguration.WS_PATH);
        assertThat(registration.origins).containsExactly("*");
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value; }
            @Override public T getIfAvailable() { return value; }
        };
    }

    private static final class RecordingRegistration implements WebSocketHandlerRegistration {
        private WebSocketHandler handler;
        private String[] paths;
        private String[] origins;
        @Override public WebSocketHandlerRegistration addHandler(WebSocketHandler handler, String... paths) {
            this.handler = handler; this.paths = paths; return this;
        }
        @Override public WebSocketHandlerRegistration setHandshakeHandler(HandshakeHandler handler) { return this; }
        @Override public WebSocketHandlerRegistration addInterceptors(HandshakeInterceptor... interceptors) {
            return this;
        }
        @Override public WebSocketHandlerRegistration setAllowedOrigins(String... origins) {
            this.origins = origins; return this;
        }
        @Override public WebSocketHandlerRegistration setAllowedOriginPatterns(String... patterns) { return this; }
        @Override public SockJsServiceRegistration withSockJS() { return null; }
    }
}
