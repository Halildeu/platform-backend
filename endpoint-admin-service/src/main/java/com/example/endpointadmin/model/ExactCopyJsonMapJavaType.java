package com.example.endpointadmin.model;

import com.fasterxml.jackson.core.type.TypeReference;
import org.hibernate.type.SqlTypes;
import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.AbstractJavaType;
import org.hibernate.type.descriptor.java.MutableMutabilityPlan;
import org.hibernate.type.descriptor.jdbc.JdbcType;
import org.hibernate.type.descriptor.jdbc.JdbcTypeIndicators;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A JSON map whose copy equals the original. Hibernate copies a JSON attribute by
 * writing and reading it, which turns an {@code Instant} into a rounded double: it
 * then inserts the rounded value and, as the copy never equals the original, updates
 * the row on every flush. Here only the maps and lists are copied, so a change at any
 * depth is still found. The JSON is written and read by Hibernate's own mapper.
 *
 * <p>{@code @Mutability} cannot do this: Hibernate shares one descriptor between all
 * JSON attributes of type {@code Map<String, Object>}.
 */
public class ExactCopyJsonMapJavaType extends AbstractJavaType<Map<String, Object>> {

    public ExactCopyJsonMapJavaType() {
        super(new TypeReference<Map<String, Object>>() { }.getType(), new CopyPlan());
    }

    @Override
    public JdbcType getRecommendedJdbcType(JdbcTypeIndicators indicators) {
        return indicators.getJdbcType(SqlTypes.JSON);
    }

    @Override
    public <X> X unwrap(Map<String, Object> value, Class<X> type, WrapperOptions options) {
        if (value == null || type.isInstance(value)) {
            return type.cast(value);
        }
        throw unknownUnwrap(type);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <X> Map<String, Object> wrap(X value, WrapperOptions options) {
        if (value == null || value instanceof Map) {
            return (Map<String, Object>) value;
        }
        throw unknownWrap(value.getClass());
    }

    private static final class CopyPlan extends MutableMutabilityPlan<Map<String, Object>> {

        @Override
        @SuppressWarnings("unchecked")
        protected Map<String, Object> deepCopyNotNull(Map<String, Object> value) {
            return (Map<String, Object>) copy(value);
        }

        private static Object copy(Object value) {
            if (value instanceof Map<?, ?> map) {
                Map<Object, Object> copy = new LinkedHashMap<>();
                map.forEach((key, entry) -> copy.put(key, copy(entry)));
                return copy;
            }
            if (value instanceof List<?> list) {
                List<Object> copy = new ArrayList<>(list.size());
                list.forEach(entry -> copy.add(copy(entry)));
                return copy;
            }
            return value;
        }
    }
}
