package de.vnm.navigation.config;

import de.vnm.navigation.repository.Store;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsUtils;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * While the store is not ready (not reached yet, or the one-off copy is running, meta#576) every
 * API route answers 503, after the credential check and before the handler: a handler run against
 * a half-filled store would spend a game request on data that is about to be there.
 */
@Configuration
public class StoreGateConfig implements WebMvcConfigurer {

    private final ObjectProvider<Store> store;

    public StoreGateConfig(ObjectProvider<Store> store) {
        this.store = store;   // absent in web-slice tests
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (!CorsUtils.isPreFlightRequest(request)) {   // a browser must still be let in to see the 503
                    store.ifAvailable(Store::requireReady);
                }
                return true;
            }
        }).addPathPatterns("/api/navigation/v1/**").order(Ordered.LOWEST_PRECEDENCE);
    }
}
