package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import static org.junit.jupiter.api.Assertions.*;

class SpringMvcRouteRefresherTest {
    @Configuration
    @EnableWebMvc
    static class WebConfig { }
    @RestController
    static class OriginalController {
        @GetMapping("/old") public String old() { return "old"; }
    }

    @RestController
    static class NewController {
        @GetMapping("/new") public String changed() { return "new"; }
    }

    @RestController
    static class ConflictingController {
        @GetMapping("/old") public String conflict() { return "conflict"; }
    }

    @Test
    void rescansRoutesAndRestoresThemWhenRegistrationFails() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("controller", OriginalController.class);
            context.registerBean("mapping", RequestMappingHandlerMapping.class);
            context.refresh();
            RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);
            assertTrue(routes(mapping).contains("/old"));

            context.registerBean("conflict", ConflictingController.class);
            SpringMvcRouteRefresher.refreshRoutes(context);
            assertTrue(routes(mapping).contains("/old"));
            assertEquals(1, mapping.getHandlerMethods().size());

            context.removeBeanDefinition("conflict");
            context.removeBeanDefinition("controller");
            context.registerBean("controller", NewController.class);
            SpringMvcRouteRefresher.refreshRoutes(context);
            assertTrue(routes(mapping).contains("/new"));
            assertFalse(routes(mapping).contains("/old"));
        }
    }

    @Test
    void preservesTrackedManualRoutesAndSupportsRemoval() throws Exception {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("controller", OriginalController.class);
            context.registerBean("mapping", RequestMappingHandlerMapping.class);
            context.refresh();
            RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);
            RequestMappingInfo manual = RequestMappingInfo.paths("/manual").build();
            mapping.registerMapping(manual, "controller", OriginalController.class.getMethod("old"));
            SpringMvcManualMappings.registered(mapping, manual);

            SpringMvcRouteRefresher.refreshRoutes(context);
            assertTrue(routes(mapping).contains("/manual"));
            assertTrue(routes(mapping).contains("/old"));

            mapping.unregisterMapping(manual);
            SpringMvcManualMappings.unregistered(mapping, manual);
            SpringMvcRouteRefresher.refreshRoutes(context);
            assertFalse(routes(mapping).contains("/manual"));
        }
    }

    @Test
    void dispatchesRequestsUsingUpdatedRoutes() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(WebConfig.class, OriginalController.class);
            context.refresh();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            assertEquals(200, mvc.perform(get("/old")).andReturn().getResponse().getStatus());

            DefaultListableBeanFactory factory = (DefaultListableBeanFactory) context.getBeanFactory();
            factory.removeBeanDefinition(context.getBeanNamesForType(OriginalController.class)[0]);
            factory.registerBeanDefinition("controller", new RootBeanDefinition(NewController.class));
            SpringMvcRouteRefresher.refreshRoutes(context);
            assertEquals(404, mvc.perform(get("/old")).andReturn().getResponse().getStatus());
            var response = mvc.perform(get("/new")).andReturn().getResponse();
            assertEquals(200, response.getStatus());
            assertEquals("new", response.getContentAsString());
        }
    }

    @Test
    void discoversExistingWebContextAndPreservesEarlierManualRoute() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(WebConfig.class, OriginalController.class);
            context.refresh();
            RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);
            OriginalController controller = context.getBean(OriginalController.class);
            RequestMappingInfo manual = RequestMappingInfo.paths("/manual")
                    .options(mapping.getBuilderConfiguration()).build();
            mapping.registerMapping(manual, controller, OriginalController.class.getMethod("old"));
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

            SpringContextRegistry.registerDispatcher(mvc.getDispatcherServlet());
            assertTrue(SpringContextRegistry.activeContexts().contains(context));
            assertTrue(SpringMvcManualMappings.snapshot(mapping).contains(manual));
            assertEquals(1, SpringMvcManualMappings.snapshot(mapping).size());
            SpringMvcRouteRefresher.refreshRoutes(context);
            assertEquals(200, mvc.perform(get("/manual")).andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(get("/old")).andReturn().getResponse().getStatus());
        }
    }

    private static String routes(RequestMappingHandlerMapping mapping) {
        return mapping.getHandlerMethods().keySet().toString();
    }
}
