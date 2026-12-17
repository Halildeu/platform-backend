package com.example.endpointadmin.audit;

import com.example.endpointadmin.model.EndpointAuditEvent;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamWriteConstraints;
import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializable;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HexFormat;
import java.util.Map;
import java.util.SortedMap;
import java.util.UUID;

/**
 * BE-016 — Audit integrity hash-chain support (Codex 019e4f8e plan-time AGREE).
 *
 * <p>Produces a deterministic canonical payload for an {@link EndpointAuditEvent}
 * and computes the chained {@code event_hash}.
 *
 * <h2>Canonical payload — fixed field set</h2>
 * The hash covers exactly: {@code id, tenant_id, device_id, command_id,
 * event_type, action, performed_by_subject, correlation_id, metadata,
 * before_state, after_state, occurred_at, event_hash_alg, event_hash_version}.
 *
 * <p>The hash columns themselves ({@code event_hash}, {@code prev_event_hash})
 * are NEVER part of the canonical payload — chain linkage is applied as an
 * outer composition so "payload canonical form" and "chain composition" stay
 * independent (Codex 019e4f8e).
 *
 * <h2>Determinism guarantees</h2>
 * <ul>
 *   <li>JSON object keys sorted ({@link SerializationFeature#ORDER_MAP_ENTRIES_BY_KEYS}
 *       + alphabetic field order on the root object).</li>
 *   <li>{@link Instant} normalized to microsecond precision (Postgres
 *       {@code timestamp(6)}) then {@code ISO_INSTANT} formatted, so a row
 *       re-read from Postgres hashes identically to the in-memory pre-insert
 *       value.</li>
 *   <li>{@link UUID} lowercase canonical string.</li>
 *   <li>{@code null} fields emitted as JSON {@code null} (stable null policy).</li>
 * </ul>
 *
 * <h2>Chain composition</h2>
 * {@code event_hash = SHA-256( DOMAIN_PREFIX \n "prev=" <prev|GENESIS> \n
 * "payload=" <canonical-json> )} — domain-separated + versioned so a future
 * canonicalization change can bump {@link #HASH_VERSION} without colliding
 * with v1 hashes.
 */
public final class AuditChainSupport {

    /** Hash algorithm label persisted to {@code event_hash_alg}. */
    public static final String HASH_ALGORITHM = "SHA-256";

    /** Canonicalization scheme version persisted to {@code event_hash_version}. */
    public static final int HASH_VERSION = 1;

    /** Domain-separation prefix — prevents cross-context hash reuse. */
    public static final String DOMAIN_PREFIX = "endpoint-admin-audit:v1";

    /** Sentinel for the per-tenant GENESIS row (no previous hash). */
    public static final String GENESIS = "GENESIS";

    private static final HexFormat HEX = HexFormat.of();

    /**
     * Object mapper dedicated to canonicalization — map entries sorted by key
     * so {@code metadata}/{@code before_state}/{@code after_state} JSON is
     * deterministic regardless of insertion order.
     */
    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private AuditChainSupport() {
    }

    /**
     * Build the canonical JSON payload string for an audit event. The event's
     * {@code occurredAt} MUST already be set (the caller normalizes it before
     * hashing — see {@link #normalizeTimestamp(Instant)}).
     */
    public static String canonicalPayload(EndpointAuditEvent event) {
        ObjectNode root = CANONICAL_MAPPER.createObjectNode();
        // Alphabetic field order on the root object for determinism.
        root.put("action", event.getAction());
        putJson(root, "after_state", event.getAfterState());
        putJson(root, "before_state", event.getBeforeState());
        root.put("command_id", uuidOrNull(event.getCommand() == null ? null : event.getCommand().getId()));
        root.put("correlation_id", event.getCorrelationId());
        root.put("device_id", uuidOrNull(event.getDevice() == null ? null : event.getDevice().getId()));
        // BE-016 (Codex 019e4f8e P2-3): hash the STORED alg/version values, not
        // the current constants — so a tamper of these columns is detectable
        // and versioned verification stays sound. record() sets them before
        // computeEventHash() is called, so they are populated here.
        root.put("event_hash_alg", event.getEventHashAlg());
        root.put("event_hash_version", event.getEventHashVersion());
        root.put("event_type", event.getEventType());
        root.put("id", uuidOrNull(event.getId()));
        putJson(root, "metadata", event.getMetadata());
        root.put("occurred_at", event.getOccurredAt() == null ? null
                : event.getOccurredAt().toString());
        root.put("performed_by_subject", event.getPerformedBySubject());
        root.put("tenant_id", uuidOrNull(event.getTenantId()));
        try {
            return CANONICAL_MAPPER.writer()
                    .with(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
                    .writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException("Audit canonical payload serialization failed", ex);
        }
    }

    /**
     * Compute the chained {@code event_hash} for an event given the previous
     * row's hash ({@code null} = tenant GENESIS).
     */
    public static String computeEventHash(String prevEventHash, EndpointAuditEvent event) {
        String prev = (prevEventHash == null || prevEventHash.isBlank()) ? GENESIS : prevEventHash;
        String composed = DOMAIN_PREFIX + "\n"
                + "prev=" + prev + "\n"
                + "payload=" + canonicalPayload(event);
        return sha256Hex(composed);
    }

    /**
     * Largest magnitude (exclusive) for which a {@code double}/{@code float} is accepted. From 1e7 on,
     * Java prints the value in scientific notation ({@code 1.0E7}) and Postgres jsonb stores it as a plain
     * number ({@code 10000000}), which is read back as an integer: the stored row no longer hashes like the
     * value that was hashed at write time (BE-016).
     */
    static final double MAX_ROUND_TRIP_SAFE_FLOATING = 1.0E7;

    /** The package of Jackson's standard {@link JsonNode} classes; other node classes are refused. */
    private static final String JACKSON_NODE_PACKAGE = "com.fasterxml.jackson.databind.node";

    /**
     * BE-016 — supported-input contract for hash-chain v1 (the v1 algorithm, existing hashes and rows are unchanged).
     *
     * <p>The hash is computed by the canonical mapper over the in-memory values before the INSERT; the row is
     * written by Hibernate's own mapper (with the Jackson modules found on the classpath), stored as jsonb and
     * verified over the values read back. Both mappers must therefore write the same JSON, and jsonb must give it
     * back unchanged. That is only knowable for forms fixed by Jackson itself, so the contract is <b>closed</b> and
     * decided on the Java values alone, without serializing them (a custom form is never invoked, so it cannot
     * write something else or recurse). Accepted, walked through nested values:
     * <ul>
     *   <li>{@code null}, {@link String}, {@link Boolean}, {@link Integer}, {@link Long}, {@link Short},
     *       {@link Byte}, {@link BigInteger} and {@link UUID}, as exactly these classes (a {@code BigInteger}
     *       subclass is refused);</li>
     *   <li>{@link Double}/{@link Float} that are finite, not {@code -0.0} and below
     *       {@link #MAX_ROUND_TRIP_SAFE_FLOATING} in magnitude;</li>
     *   <li>enums written as their name (no Jackson annotation), or whose {@code @JsonValue} is a no-argument
     *       {@code String} method or a {@code String} field (such as the product's wire-string enums);
     *       {@code @JsonCreator} is allowed, it only affects reading; an enum that implements
     *       {@code JsonSerializable} is refused, Jackson writes it with its own code;</li>
     *   <li>maps with {@link String} keys and collections whose class is a JDK {@code java.util} class (a sorted
     *       map only if it iterates its keys in natural order), {@code Object[]} and
     *       {@code int/long/short/boolean/double/float} arrays;</li>
     *   <li>the standard Jackson nodes: object nodes whose fields are already in sorted key order, array, text,
     *       boolean, null and integer nodes, and floating nodes under the same floating rule.</li>
     * </ul>
     * Everything else is refused, notably any other custom form ({@code @JsonSerialize}, {@code @JsonFormat},
     * {@code @JsonProperty} on a constant, a {@code @JsonValue} of another type, an annotation on an interface of
     * the enum), collections and maps outside the JDK even without annotations, {@code BigDecimal}/decimal nodes
     * (scale is lost through the re-read {@code Double}), non-String map keys, beans and records,
     * {@code byte[]}/{@code char[]}, binary, POJO and missing nodes, node classes outside Jackson's node package,
     * and date/time or {@code Optional} values. Sizes are bounded by the limits of the reader that re-reads the
     * row and of the canonical writer, taken from Jackson's {@link StreamReadConstraints} and
     * {@link StreamWriteConstraints} defaults: integer digits, string and key length, and nesting depth (a column
     * value nested to that limit still re-reads and hashes identically; one level more fails on both).
     *
     * @param field name of the column, used in the error path ({@code metadata}, {@code before_state}, ...)
     * @throws IllegalArgumentException naming the offending path
     */
    public static void requireRoundTripSafeValues(String field, Object value) {
        StreamReadConstraints read = StreamReadConstraints.defaults();
        int maxDepth = Math.min(read.getMaxNestingDepth(), StreamWriteConstraints.defaults().getMaxNestingDepth());
        new RoundTripGuard(read, maxDepth).check(field, value);
    }

    /**
     * Walks a column value iteratively (an explicit stack, so a value nested up to the reader limit cannot
     * overflow the thread stack); the path of a value is only built when it is refused.
     */
    private record RoundTripGuard(StreamReadConstraints limits, int maxDepth) {

        /** One value to visit; {@code depth} counts the JSON containers above it (the column value has 0). */
        private record Item(Item parent, String segment, Object value, int depth) {
            String path() {
                Deque<String> parts = new ArrayDeque<>();
                for (Item i = this; i != null; i = i.parent) {
                    parts.push(i.segment);
                }
                return String.join("", parts);
            }

            Item child(String segment, Object childValue) {
                return new Item(this, segment, childValue, depth + 1);
            }
        }

        void check(String field, Object value) {
            Deque<Item> todo = new ArrayDeque<>();
            todo.push(new Item(null, field, value, 0));
            while (!todo.isEmpty()) {
                visit(todo.pop(), todo);
            }
        }

        private void visit(Item it, Deque<Item> todo) {
            Object value = it.value();
            // the scalar classes below are final, so instanceof is an exact class check; BigInteger is not
            // final and is matched by class equality further down, so a subclass cannot bring its own form
            if (value == null || value instanceof Boolean || value instanceof Integer || value instanceof Long
                    || value instanceof Short || value instanceof Byte || value instanceof UUID) {
                return;
            }
            if (value instanceof Enum<?> constant) {
                requireVerifiedEnum(it, constant);
                return;
            }
            if (value instanceof String s) {
                requireStringLength(it, s);
                return;
            }
            if (value.getClass() == BigInteger.class) {
                requireDigits(it, (BigInteger) value);
                return;
            }
            if (value instanceof Double || value instanceof Float) {
                requireSafeFloating(it, ((Number) value).doubleValue(), value);
                return;
            }
            if (value instanceof JsonNode node) {
                if (!JACKSON_NODE_PACKAGE.equals(node.getClass().getPackageName())) {
                    throw unsupported(it.path(), "a JSON node class outside Jackson's node package ("
                            + node.getClass().getName() + ")");
                }
                visitNode(it, node, todo);
                return;
            }
            if (value instanceof Map<?, ?> map) {
                requireJdkContainer(it, map);
                enter(it);
                String previous = null;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (!(e.getKey() instanceof String key)) {
                        throw unsupported(it.path() + "." + e.getKey(), "a non-String map key ("
                                + (e.getKey() == null ? "null" : e.getKey().getClass().getSimpleName()) + ")");
                    }
                    requireKeyLength(it, key);
                    // the canonical mapper keeps a sorted map's own order, the re-read map is key-sorted
                    if (map instanceof SortedMap<?, ?> && previous != null && previous.compareTo(key) >= 0) {
                        throw unsupported(it.path(), "a sorted map whose keys are not in natural order");
                    }
                    previous = key;
                    todo.push(it.child("." + key, e.getValue()));
                }
                return;
            }
            if (value instanceof Collection<?> items) {
                requireJdkContainer(it, items);
                enter(it);
                int i = 0;
                for (Object item : items) {
                    todo.push(it.child("[" + i++ + "]", item));
                }
                return;
            }
            if (value instanceof Object[] items) {
                enter(it);
                for (int i = 0; i < items.length; i++) {
                    todo.push(it.child("[" + i + "]", items[i]));
                }
                return;
            }
            if (value instanceof int[] || value instanceof long[] || value instanceof short[]
                    || value instanceof boolean[]) {
                enter(it);
                return;
            }
            if (value instanceof double[] items) {
                enter(it);
                for (int i = 0; i < items.length; i++) {
                    requireSafeFloating(it.child("[" + i + "]", items[i]), items[i], items[i]);
                }
                return;
            }
            if (value instanceof float[] items) {
                enter(it);
                for (int i = 0; i < items.length; i++) {
                    requireSafeFloating(it.child("[" + i + "]", items[i]), items[i], items[i]);
                }
                return;
            }
            throw unsupported(it.path(), describe(value));
        }

        private void visitNode(Item it, JsonNode node, Deque<Item> todo) {
            switch (node.getNodeType()) {
                case NULL, BOOLEAN -> { }
                case STRING -> requireStringLength(it, node.textValue());
                case NUMBER -> {
                    if (node.isIntegralNumber()) {
                        requireDigits(it, node.bigIntegerValue());
                    } else if (node.isDouble() || node.isFloat()) {
                        requireSafeFloating(it, node.doubleValue(), node);
                    } else {
                        throw unsupported(it.path(), describe(node));   // DecimalNode
                    }
                }
                case OBJECT -> {
                    enter(it);
                    String previous = null;
                    for (Map.Entry<String, JsonNode> e : node.properties()) {
                        requireKeyLength(it, e.getKey());
                        // a node, a sorted map with its own comparator or a custom form is written in its own
                        // field order, while the re-read value is a key-sorted map: only a sorted object matches
                        if (previous != null && previous.compareTo(e.getKey()) >= 0) {
                            throw unsupported(it.path(), "a JSON object whose fields are not written in sorted key order");
                        }
                        previous = e.getKey();
                        todo.push(it.child("." + e.getKey(), e.getValue()));
                    }
                }
                case ARRAY -> {
                    enter(it);
                    for (int i = 0; i < node.size(); i++) {
                        todo.push(it.child("[" + i + "]", node.get(i)));
                    }
                }
                default -> throw unsupported(it.path(), describe(node));   // BINARY, POJO, MISSING
            }
        }

        /**
         * Only JDK maps and collections: their form is fixed by Jackson, while any other class may carry its own
         * (de)serialization, so it is refused without looking at it further.
         */
        private static void requireJdkContainer(Item it, Object container) {
            Class<?> type = container.getClass();
            if (type.getModule() != Map.class.getModule() || !type.getPackageName().startsWith("java.util")) {
                throw unsupported(it.path(), "a map or collection outside the JDK (" + type.getName() + ")");
            }
        }

        /**
         * An enum is written as its name unless Jackson annotations change that. The only change accepted is a
         * {@code @JsonValue} that is a no-argument {@code String} method or a {@code String} field; any other
         * Jackson annotation on the enum, its constants or its interfaces (except {@code @JsonCreator}, which
         * only affects reading) is refused, and so is an enum that implements {@link JsonSerializable} (directly or
         * through an interface), which Jackson writes with its own code. Nothing is serialized: the wire string is read to check its length.
         */
        private void requireVerifiedEnum(Item it, Enum<?> constant) {
            Class<?> type = constant.getDeclaringClass();
            // Jackson writes a JsonSerializable with its own serialize(), whatever its annotations say
            if (JsonSerializable.class.isAssignableFrom(constant.getClass())) {
                throw unsupported(it.path(), "an enum with its own JSON writer (" + type.getName() + " is JsonSerializable)");
            }
            Member wire = null;
            for (Class<?> c : enumTypeAndInterfaces(type, constant.getClass())) {
                if (hasJacksonAnnotation(c)) {
                    throw unsupported(it.path(), "an enum with a custom JSON form (" + c.getName() + ")");
                }
                for (Field f : c.getDeclaredFields()) {
                    if (!hasJacksonAnnotation(f)) {
                        continue;
                    }
                    if (f.isAnnotationPresent(JsonValue.class) && f.getType() == String.class
                            && !Modifier.isStatic(f.getModifiers()) && jacksonAnnotationCount(f) == 1 && wire == null) {
                        wire = new Member(f, null);
                    } else {
                        throw unsupported(it.path(), "an enum with a custom JSON form (" + c.getName() + "." + f.getName() + ")");
                    }
                }
                for (Method m : c.getDeclaredMethods()) {
                    if (!hasJacksonAnnotation(m) || (m.isAnnotationPresent(JsonCreator.class) && jacksonAnnotationCount(m) == 1)) {
                        continue;
                    }
                    if (m.isAnnotationPresent(JsonValue.class) && m.getReturnType() == String.class && m.getParameterCount() == 0
                            && !Modifier.isStatic(m.getModifiers()) && jacksonAnnotationCount(m) == 1 && wire == null) {
                        wire = new Member(null, m);
                    } else {
                        throw unsupported(it.path(), "an enum with a custom JSON form (" + c.getName() + "." + m.getName() + ")");
                    }
                }
            }
            if (wire != null) {
                requireStringLength(it, wire.read(it, constant));
            }
        }

        /** The {@code @JsonValue} field or method of an enum. */
        private record Member(Field field, Method method) {
            String read(Item it, Enum<?> constant) {
                try {
                    AnnotatedElement e = field != null ? field : method;
                    ((java.lang.reflect.AccessibleObject) e).setAccessible(true);
                    Object v = field != null ? field.get(constant) : method.invoke(constant);
                    return (String) v;
                } catch (ReflectiveOperationException | RuntimeException ex) {
                    throw unsupported(it.path(), "an enum whose @JsonValue cannot be read (" + ex.getClass().getSimpleName() + ")");
                }
            }
        }

        private static java.util.List<Class<?>> enumTypeAndInterfaces(Class<?> type, Class<?> constantClass) {
            java.util.List<Class<?>> out = new java.util.ArrayList<>();
            Deque<Class<?>> todo = new ArrayDeque<>();
            todo.push(type);
            if (constantClass != type) {
                todo.push(constantClass);
            }
            while (!todo.isEmpty()) {
                Class<?> c = todo.pop();
                if (!out.contains(c)) {
                    out.add(c);
                    for (Class<?> i : c.getInterfaces()) {
                        todo.push(i);
                    }
                }
            }
            return out;
        }

        private static boolean hasJacksonAnnotation(AnnotatedElement e) {
            return jacksonAnnotationCount(e) > 0;
        }

        private static int jacksonAnnotationCount(AnnotatedElement e) {
            int n = 0;
            for (Annotation a : e.getDeclaredAnnotations()) {
                Class<? extends Annotation> t = a.annotationType();
                if (t.getName().startsWith("com.fasterxml.jackson.") || t.isAnnotationPresent(JacksonAnnotationsInside.class)) {
                    n++;
                }
            }
            return n;
        }

        /** A container at {@code depth} is JSON nesting level {@code depth + 1} (the column value is level 1). */
        private void enter(Item it) {
            if (it.depth() + 1 > maxDepth) {
                throw unsupported(it.path(), "nesting deeper than " + maxDepth + " levels");
            }
        }

        private void requireStringLength(Item it, String s) {
            if (s.length() > limits.getMaxStringLength()) {
                throw unsupported(it.path(), "a string longer than " + limits.getMaxStringLength() + " characters");
            }
        }

        private void requireKeyLength(Item it, String key) {
            if (key.length() > limits.getMaxNameLength()) {
                throw unsupported(it.path(), "a key longer than " + limits.getMaxNameLength() + " characters");
            }
        }

        private void requireDigits(Item it, BigInteger b) {
            if (b.abs().toString().length() > limits.getMaxNumberLength()) {
                throw unsupported(it.path(), "an integer longer than " + limits.getMaxNumberLength() + " digits");
            }
        }

        private static void requireSafeFloating(Item it, double d, Object shown) {
            boolean negativeZero = d == 0.0 && Double.doubleToRawLongBits(d) != 0L;
            if (!Double.isFinite(d) || negativeZero || Math.abs(d) >= MAX_ROUND_TRIP_SAFE_FLOATING) {
                throw unsupported(it.path(), describe(shown) + " " + shown);
            }
        }

        private static String describe(Object value) {
            return value.getClass().getSimpleName();
        }
    }

    private static IllegalArgumentException unsupported(String path, String what) {
        return new IllegalArgumentException("Audit value at " + path + " (" + what + ") is not stored identically "
                + "by PostgreSQL jsonb or cannot be re-read, so the audit hash-chain v1 could not verify it; "
                + "record it as a supported value (see AuditChainSupport#requireRoundTripSafeValues).");
    }

    /**
     * Normalize an instant to microsecond precision so a value re-read from a
     * Postgres {@code timestamp(6)} column hashes identically to its
     * pre-insert form.
     */
    public static Instant normalizeTimestamp(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
    }

    private static void putJson(ObjectNode root, String field, Map<String, Object> value) {
        if (value == null) {
            root.putNull(field);
            return;
        }
        JsonNode node = CANONICAL_MAPPER.valueToTree(value);
        root.set(field, node);
    }

    private static String uuidOrNull(UUID uuid) {
        return uuid == null ? null : uuid.toString().toLowerCase();
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance(HASH_ALGORITHM);
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HEX.formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }
}
