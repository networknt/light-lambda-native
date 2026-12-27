package com.networknt.aws.lambda.handler;

import com.networknt.handler.config.HandlerConfig;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PackagedHandlersTest {
    @Test
    void everyChainAndPathReferenceHasAPackagedHandler() throws Exception {
        // Test resources shadow values.yml on the test classpath. Read the production output directly.
        var classes = Path.of(Handler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var values = YAMLMapper.builder().build().readTree(classes.resolve("config/values.yml").toFile());
        Set<String> aliases = new HashSet<>();
        for (var definition : values.get("handler.handlers")) {
            var handler = Handler.splitClassAndName(definition.asText());
            assertTrue(LambdaHandler.class.isAssignableFrom(handler.second), handler.first);
            assertTrue(aliases.add(handler.first), handler.first);
        }
        var config = HandlerConfig.load();
        var missing = new HashSet<String>();
        config.getChains().values().forEach(missing::addAll);
        missing.addAll(config.getDefaultHandlers());
        config.getPaths().forEach(path -> missing.addAll(path.getExec()));
        missing.removeAll(config.getChains().keySet());
        missing.removeAll(aliases);
        assertTrue(missing.isEmpty(), "Missing packaged handlers: " + missing);
    }
}
