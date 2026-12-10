package com.qai.contracts;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Set;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

/**
 * Loads the shared JSON Schemas (copied onto the test classpath from packages/contracts/schemas by the POM) and
 * validates JSON produced by Java against them, using the same Jackson settings as the application.
 */
public final class ContractSchemas {

    public static final String ID_PREFIX =
        "https://contracts.q-ai.internal/v1/";

    /** Mirrors spring.jackson.* in application.yml. */
    public static final ObjectMapper MAPPER = Jackson2ObjectMapperBuilder.json()
        .serializationInclusion(JsonInclude.Include.NON_NULL)
        .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .build();

    private static final JsonSchemaFactory FACTORY =
        JsonSchemaFactory.getInstance(
            SpecVersion.VersionFlag.V202012,
            builder ->
                builder.schemaMappers(mappers ->
                    mappers.mapPrefix(ID_PREFIX, "classpath:contracts/v1/")
                )
        );

    private static final SchemaValidatorsConfig CONFIG =
        SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();

    private ContractSchemas() {}

    public static JsonSchema schema(String file) {
        return FACTORY.getSchema(SchemaLocation.of(ID_PREFIX + file), CONFIG);
    }

    public static JsonSchema schema(String file, String def) {
        return FACTORY.getSchema(
            SchemaLocation.of(ID_PREFIX + file + "#/$defs/" + def),
            CONFIG
        );
    }

    public static Set<ValidationMessage> validate(
        JsonSchema schema,
        Object value
    ) {
        return schema.validate(MAPPER.valueToTree(value));
    }

    public static JsonNode readData(String file) {
        try (
            InputStream in = ContractSchemas.class
                .getClassLoader()
                .getResourceAsStream("contracts/v1/" + file)
        ) {
            if (in == null) {
                throw new IllegalStateException(
                    "Contract file not on classpath: " + file
                );
            }
            return MAPPER.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
