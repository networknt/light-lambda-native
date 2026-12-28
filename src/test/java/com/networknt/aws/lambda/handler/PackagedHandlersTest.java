package com.networknt.aws.lambda.handler;

import com.networknt.config.JsonMapper;
import com.networknt.handler.config.HandlerConfig;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PackagedHandlersTest {
    @Test
    void cacheInspectionRequiresAnExplicitRoute() {
        var config = HandlerConfig.load();
        assertFalse(config.getDefaultHandlers().contains("cache"));
        config.getChains().forEach((name, handlers) -> assertFalse(handlers.contains("cache"), name));
        config.getPaths().forEach(path -> assertFalse(path.getExec().contains("cache"), path.getPath()));
    }

    @Test
    void everyChainAndPathReferenceHasAPackagedHandler() throws Exception {
        // Test resources shadow values.yml on the test classpath. Read the production output directly.
        var classes = Path.of(Handler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var values = YAMLMapper.builder().build().readTree(classes.resolve("config/values.yml").toFile());
        var reflection = JsonMapper.string2List(Files.readString(Path.of("reflect.json")));
        Set<String> missingConstructors = new HashSet<>();
        Set<String> aliases = new HashSet<>();
        for (var definition : values.get("handler.handlers")) {
            var handler = Handler.splitClassAndName(definition.asText());
            assertTrue(LambdaHandler.class.isAssignableFrom(handler.second), handler.first);
            assertTrue(aliases.add(handler.first), handler.first);
            String name = handler.second.getName();
            assertTrue(handler.second.getDeclaredConstructor().canAccess(null), name);
            if (reflection.stream().noneMatch(entry -> name.equals(entry.get("name")) && registersConstructor(entry))) {
                missingConstructors.add(name);
            }
        }
        assertTrue(missingConstructors.isEmpty(), "Missing native handler constructors: " + missingConstructors);
        var config = HandlerConfig.load();
        var missing = new HashSet<String>();
        config.getChains().values().forEach(missing::addAll);
        missing.addAll(config.getDefaultHandlers());
        config.getPaths().forEach(path -> missing.addAll(path.getExec()));
        missing.removeAll(config.getChains().keySet());
        missing.removeAll(aliases);
        assertTrue(missing.isEmpty(), "Missing packaged handlers: " + missing);
    }

    private static boolean registersConstructor(Map<String, Object> entry) {
        if (Boolean.TRUE.equals(entry.get("allDeclaredConstructors"))
                || Boolean.TRUE.equals(entry.get("allPublicConstructors"))) return true;
        if (!(entry.get("methods") instanceof List<?> methods)) return false;
        return methods.stream().anyMatch(method -> method instanceof Map<?, ?> member
                && "<init>".equals(member.get("name")) && List.of().equals(member.get("parameterTypes")));
    }
}
