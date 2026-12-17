package com.example.endpointadmin.audit;

import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonSerializable;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.jsontype.TypeSerializer;

import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * BE-016 — values whose JSON form is not what their Java type suggests: a sorted map with its own
 * comparator, enums with a custom {@code @JsonValue}, and a collection with a custom serializer. The
 * hash-chain v1 input check has to judge them by the JSON they really write.
 */
final class AuditSerialisationSamples {

    private AuditSerialisationSamples() {
    }

    static final int MAX_DIGITS = StreamReadConstraints.defaults().getMaxNumberLength();

    /** A {@link TreeMap} in reverse key order: written {@code {"z":2,"a":1}}, re-read and hashed as {@code {"a":1,"z":2}}. */
    static TreeMap<String, Object> reverseSorted() {
        TreeMap<String, Object> m = new TreeMap<>(Comparator.reverseOrder());
        m.put("a", 1);
        m.put("z", 2);
        return m;
    }

    /** A case-insensitive {@link TreeMap}: written {@code {"a":..,"B":..}}, re-read in natural order {@code "B" < "a"}. */
    static TreeMap<String, Object> caseInsensitive() {
        TreeMap<String, Object> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        m.put("a", 1);
        m.put("B", 2);
        return m;
    }

    /** A case-insensitive {@link TreeMap} whose keys happen to be in natural order too: round-trips. */
    static TreeMap<String, Object> caseInsensitiveButNaturalOrder() {
        TreeMap<String, Object> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        m.put("a", 1);
        m.put("b", 2);
        return m;
    }

    /** Writes an integer one digit longer than the JSON reader accepts. */
    enum OversizedNumberCode {
        X;

        @JsonValue
        BigInteger json() {
            return BigInteger.TEN.pow(MAX_DIGITS);                       // MAX_DIGITS + 1 digits
        }
    }

    /** Writes an integer exactly at the reader limit: round-trips. */
    enum MaxNumberCode {
        X;

        @JsonValue
        BigInteger json() {
            return BigInteger.TEN.pow(MAX_DIGITS - 1);                   // MAX_DIGITS digits
        }
    }

    /** Writes {@code 1.0E7}, which jsonb stores and returns as the integer {@code 10000000}. */
    enum LargeFloatingCode {
        X;

        @JsonValue
        double json() {
            return 1.0E7;
        }
    }

    /** Writes a small floating value: round-trips. */
    enum SmallFloatingCode {
        X;

        @JsonValue
        double json() {
            return 0.5;
        }
    }

    /** Writes a lowercase wire string, as the product's policy enums do: round-trips. */
    enum WireStringCode {
        OK;

        @JsonValue
        String json() {
            return "ok";
        }
    }

    /** Writes a map in reverse key order. */
    enum ReverseMapCode {
        X;

        @JsonValue
        Map<String, Object> json() {
            return reverseSorted();
        }
    }

    /** Writes an ordinary map (the canonical mapper sorts it): round-trips. */
    enum PlainMapCode {
        X;

        @JsonValue
        Map<String, Object> json() {
            Map<String, Object> m = new HashMap<>();
            m.put("z", 2);
            m.put("a", 1);
            return m;
        }
    }

    /** Writes a map nested {@code depth} levels deep (the value placed in the column adds one more). */
    static Map<String, Object> nested(int depth) {
        Map<String, Object> root = new HashMap<>();
        Map<String, Object> cur = root;
        for (int i = 1; i < depth; i++) {
            Map<String, Object> next = new HashMap<>();
            cur.put("n", next);
            cur = next;
        }
        cur.put("leaf", 1);
        return root;
    }

    /** Writes a map as deep as the reader allows, so it is one level too deep once inside a column. */
    enum TooDeepCode {
        X;

        @JsonValue
        Map<String, Object> json() {
            return nested(Math.min(StreamReadConstraints.defaults().getMaxNestingDepth(),
                    com.fasterxml.jackson.core.StreamWriteConstraints.defaults().getMaxNestingDepth()));
        }
    }

    /** Writes a map that contains itself. */
    enum CyclicCode {
        X;

        @JsonValue
        Map<String, Object> json() {
            Map<String, Object> m = new HashMap<>();
            m.put("self", m);
            return m;
        }
    }

    /** A collection whose custom serializer writes {@code 1.0E7} instead of an array. */
    @JsonSerialize(using = LargeFloatingListSerializer.class)
    static final class LargeFloatingList extends ArrayList<Object> {
    }

    static final class LargeFloatingListSerializer extends JsonSerializer<LargeFloatingList> {
        @Override
        public void serialize(LargeFloatingList value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            gen.writeNumber(1.0E7);
        }
    }

    /** A collection whose custom serializer writes an object with unsorted fields. */
    @JsonSerialize(using = UnsortedObjectListSerializer.class)
    static final class UnsortedObjectList extends ArrayList<Object> {
    }

    static final class UnsortedObjectListSerializer extends JsonSerializer<UnsortedObjectList> {
        @Override
        public void serialize(UnsortedObjectList value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            gen.writeStartObject();
            gen.writeNumberField("z", 2);
            gen.writeNumberField("a", 1);
            gen.writeEndObject();
        }
    }

    // ------------------------------------------------------------------ forms the two mappers write differently

    /**
     * Writes a {@code JsonNullable}: Hibernate's mapper (modules found on the classpath) writes {@code "ok"} /
     * {@code null}, the canonical mapper (no modules) writes the bean {@code {"present":..,"undefined":..}}.
     */
    enum NullableCode {
        PRESENT, ABSENT;

        @JsonValue
        org.openapitools.jackson.nullable.JsonNullable<String> json() {
            return this == PRESENT ? org.openapitools.jackson.nullable.JsonNullable.of("ok")
                    : org.openapitools.jackson.nullable.JsonNullable.undefined();
        }
    }

    /** A collection whose custom serializer writes the number {@code 12} from text: hashed as {@code 12.0}, stored as {@code 12}. */
    @JsonSerialize(using = TextNumberListSerializer.class)
    static final class TextNumberList extends ArrayList<Object> {
    }

    static final class TextNumberListSerializer extends JsonSerializer<TextNumberList> {
        @Override
        public void serialize(TextNumberList value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            gen.writeNumber("12");
        }
    }

    /** The same custom number, reached through an enum's {@code @JsonValue}. */
    enum TextNumberCode {
        X;

        @JsonValue
        TextNumberList json() {
            return new TextNumberList();
        }
    }

    /** A {@code @JsonValue} that returns the constant itself: serializing it never opens a JSON level. */
    enum SelfCode {
        X;

        @JsonValue
        SelfCode json() {
            return X;
        }
    }

    /** Two {@code @JsonValue}s that return each other. */
    enum PingCode {
        X;

        @JsonValue
        PongCode json() {
            return PongCode.X;
        }
    }

    enum PongCode {
        X;

        @JsonValue
        PingCode json() {
            return PingCode.X;
        }
    }

    // ------------------------------------------------------------------ boundaries of the closed contract

    /** A plain enum, written as its name by every mapper. */
    enum PlainCode { ALPHA, BETA }

    /** A {@code @JsonValue} String held in a field (also written as that string). */
    enum WireFieldCode {
        OK("ok");

        @JsonValue
        private final String wire;

        WireFieldCode(String wire) {
            this.wire = wire;
        }
    }

    /** {@code @JsonFormat} changes the written form (here: the ordinal). */
    @com.fasterxml.jackson.annotation.JsonFormat(shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.NUMBER)
    enum FormattedCode { A, B }

    /** {@code @JsonProperty} on a constant changes its written name. */
    enum RenamedCode {
        @com.fasterxml.jackson.annotation.JsonProperty("renamed") A
    }

    /** A custom serializer on the enum type. */
    @JsonSerialize(using = SerializedCodeSerializer.class)
    enum SerializedCode { A }

    static final class SerializedCodeSerializer extends JsonSerializer<SerializedCode> {
        @Override
        public void serialize(SerializedCode value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            gen.writeString("a");
        }
    }

    /** A {@code @JsonValue} that returns an object, not a String. */
    enum ObjectValueCode {
        X;

        @JsonValue
        Object json() {
            return "x";
        }
    }

    /** A collection subclass outside the JDK, without any annotation: its form is not verified, so it is refused. */
    static final class PlainList extends ArrayList<Object> {
    }

    /** A collection whose custom serializer writes a sorted object of safe values: round-trips. */
    @JsonSerialize(using = SortedObjectListSerializer.class)
    static final class SortedObjectList extends ArrayList<Object> {
    }

    static final class SortedObjectListSerializer extends JsonSerializer<SortedObjectList> {
        @Override
        public void serialize(SortedObjectList value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            gen.writeStartObject();
            gen.writeNumberField("a", 1);
            gen.writeStringField("b", "x");
            gen.writeEndObject();
        }
    }

    // ------------------------------------------------------------------ custom writers behind an accepted type

    /** Writes {@code {"z":2,"a":1}}: hashed in that order, re-read by Hibernate as {@code {"a":1,"z":2}}. */
    private static void writeReverseObject(JsonGenerator gen) throws IOException {
        gen.writeStartObject();
        gen.writeNumberField("z", 2);
        gen.writeNumberField("a", 1);
        gen.writeEndObject();
    }

    /**
     * A {@code @JsonValue} String method returning a constant, on an enum that also implements Jackson's
     * {@link JsonSerializable}: Jackson writes it with {@code serialize}, not with the {@code @JsonValue}.
     */
    enum SerializableCode implements JsonSerializable {
        X;

        @JsonValue
        String wire() {
            return "ok";
        }

        @Override
        public void serialize(JsonGenerator gen, SerializerProvider serializers) throws IOException {
            writeReverseObject(gen);
        }

        @Override
        public void serializeWithType(JsonGenerator gen, SerializerProvider serializers, TypeSerializer typeSer)
                throws IOException {
            writeReverseObject(gen);
        }
    }

    /** The same custom writer, inherited from an interface: no annotation on the enum at all. */
    interface ReverseWritten extends JsonSerializable {
        @Override
        default void serialize(JsonGenerator gen, SerializerProvider serializers) throws IOException {
            writeReverseObject(gen);
        }

        @Override
        default void serializeWithType(JsonGenerator gen, SerializerProvider serializers, TypeSerializer typeSer)
                throws IOException {
            writeReverseObject(gen);
        }
    }

    enum InheritedSerializableCode implements ReverseWritten { X }

    /** A {@link BigInteger} subclass with its own serializer: an integer in Java, an object in JSON. */
    @JsonSerialize(using = ReverseObjectSerializer.class)
    static final class CustomBigInteger extends BigInteger {
        CustomBigInteger(long v) {
            super(Long.toString(v));
        }
    }

    static final class ReverseObjectSerializer extends JsonSerializer<Object> {
        @Override
        public void serialize(Object value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            writeReverseObject(gen);
        }
    }

    /** A {@link BigInteger} subclass without any annotation: its form is not verified, so it is refused. */
    static final class PlainBigInteger extends BigInteger {
        PlainBigInteger(long v) {
            super(Long.toString(v));
        }
    }
}
