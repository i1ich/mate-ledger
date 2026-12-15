package io.github.i1ich.mateledger.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The schemas in {@code api/}, applied to what the application really sends. An undocumented status,
 * error code or field fails the test, so the contract cannot silently fall behind the code.
 */
public final class Contract {

    /** An operation of api/openapi.yaml with the statuses and error codes it documents. */
    public record Operation(String id, String method, Pattern path, JsonNode node) {

        public TreeSet<String> statuses() {
            return new TreeSet<>(node.get("responses").propertyNames());
        }

        public TreeSet<String> errorCodes() {
            TreeSet<String> codes = new TreeSet<>();
            node.get("x-error-codes").forEach(c -> codes.add(c.asString()));
            return codes;
        }
    }

    private static final JsonMapper JSON = JsonMapper.shared();
    // Tests run in core/, the contract is next to it.
    private static final JsonNode API = closed(YAMLMapper.shared().readTree(Path.of("../api/openapi.yaml")));
    private static final JsonNode BANK_FILES = JSON.readTree(Path.of("../api/bank-files.schema.json"));
    private static final SchemaRegistry REGISTRY = SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_2020_12,
            builder -> builder.schemaRegistryConfig(
                    SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()));
    private static final Map<JsonNode, Schema> COMPILED = new ConcurrentHashMap<>();
    private static final List<Operation> OPERATIONS = readOperations();

    private Contract() {
    }

    public static List<Operation> operations() {
        return OPERATIONS;
    }

    public static Operation operation(String method, String uri) {
        String path = uri.replaceFirst("\\?.*", "");
        return OPERATIONS.stream()
                .filter(o -> o.method().equals(method) && o.path().matcher(path).matches())
                .findFirst()
                .orElseThrow(() -> new AssertionError("not in api/openapi.yaml: " + method + " " + path));
    }

    /** Checks status, error code and JSON body. Pass a null body for a response that is not JSON. */
    public static void checkResponse(String method, String uri, int status, JsonNode body) {
        Operation operation = operation(method, uri);
        String what = operation.id() + " " + status;
        JsonNode response = operation.node().get("responses").get(String.valueOf(status));
        assertThat(response).as(what + " is not documented, body: " + body).isNotNull();
        if (response.has("$ref")) {
            response = API.at(response.get("$ref").asString().substring(1));
        }
        boolean error = status >= 400;
        JsonNode content = response.get("content").get(error ? "application/problem+json" : "application/json");
        if (content == null) {
            assertThat(body).as(what + " is documented as not JSON").isNull();
            return;
        }
        assertThat(body).as(what + " has no JSON body").isNotNull();
        assertValid(what, withComponents(content.get("schema")), body);
        if (error) {
            assertThat(operation.errorCodes()).as(what + ": x-error-codes").contains(body.get("code").asString());
        }
    }

    /** {@code name} is a schema under {@code components/schemas}. */
    public static void checkComponent(String name, JsonNode value) {
        ObjectNode ref = JSON.createObjectNode().put("$ref", "#/components/schemas/" + name);
        assertValid(name, withComponents(ref), value);
    }

    /** {@code kind} is batch, results or statement. Returns the number of data rows. */
    public static int checkBankFile(String kind, String csv) {
        List<String> columns = new ArrayList<>();
        BANK_FILES.get("$defs").get(kind).get("required").forEach(c -> columns.add(c.asString()));
        ObjectNode schema = JSON.createObjectNode().put("$ref", "#/$defs/" + kind);
        schema.set("$defs", BANK_FILES.get("$defs"));

        List<String> lines = csv.lines().toList();
        assertThat(lines.getFirst()).as(kind + " header").isEqualTo(String.join(",", columns));
        for (String line : lines.subList(1, lines.size())) {
            String[] fields = line.split(",", -1);
            assertThat(fields).as(line).hasSize(columns.size());
            Map<String, String> row = new LinkedHashMap<>();
            for (int i = 0; i < fields.length; i++) {
                row.put(columns.get(i), fields[i]);
            }
            assertValid(kind + " row", schema, JSON.valueToTree(row));
        }
        return lines.size() - 1;
    }

    private static void assertValid(String what, JsonNode schema, JsonNode value) {
        var errors = COMPILED.computeIfAbsent(schema, REGISTRY::getSchema).validate(value);
        assertThat(errors).as(what + " breaks its schema: " + value).isEmpty();
    }

    /** A schema on its own, with {@code #/components/...} references still resolvable. */
    private static JsonNode withComponents(JsonNode schema) {
        ObjectNode root = JSON.createObjectNode();
        root.set("components", API.get("components"));
        root.putArray("allOf").add(schema);
        return root;
    }

    /**
     * Clients must tolerate new fields, so response schemas do not forbid them. Here an undocumented
     * field is an error: every object schema that lists its properties is closed.
     */
    private static JsonNode closed(JsonNode node) {
        if (node instanceof ObjectNode object && object.has("properties") && !object.has("additionalProperties")
                && object.has("type") && "object".equals(object.get("type").asString(""))) {
            object.put("additionalProperties", false);
        }
        node.forEach(Contract::closed);
        return node;
    }

    private static List<Operation> readOperations() {
        List<Operation> operations = new ArrayList<>();
        API.get("paths").properties().forEach(path -> path.getValue().properties().forEach(operation ->
                operations.add(new Operation(operation.getValue().get("operationId").asString(),
                        operation.getKey().toUpperCase(),
                        Pattern.compile(path.getKey().replaceAll("\\{\\w+}", "[^/]+")),
                        operation.getValue()))));
        return operations;
    }
}
