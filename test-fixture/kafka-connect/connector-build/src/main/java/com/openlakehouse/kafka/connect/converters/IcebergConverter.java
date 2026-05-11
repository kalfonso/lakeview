/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package com.openlakehouse.kafka.connect.converters;

import io.confluent.connect.avro.AvroConverter;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaAndValue;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Kafka Connect converter for Iceberg pipelines. Extends AvroConverter and,
 * on {@link #toConnectData(String, byte[]) toConnectData}, wraps the
 * deserialized record under a nested {@code value} struct alongside a
 * {@code value_bytes} field carrying the raw Confluent wire-format bytes
 * (base64 encoded). It also emits a {@code ce_schemaid} header with the
 * Avro schema id parsed from the wire format.
 *
 * <p>The wrap is the load-bearing change: the Iceberg sink's
 * {@code iceberg.tables.evolve-schema-enabled=true} mode evolves the
 * target Iceberg schema by adding the top-level columns it observes.
 * With this converter the only top-level fields are {@code value} and
 * {@code value_bytes} (plus whatever SMTs add downstream:
 * {@code kafka_metadata}, {@code archival_metadata}). The Avro record
 * fields land nested under {@code value} rather than flattened onto the
 * Iceberg row.
 */
public class IcebergConverter extends AvroConverter {

    public static final String VALUE_FIELD = "value";
    public static final String VALUE_BYTES_FIELD = "value_bytes";
    public static final String SCHEMA_ID_HEADER = "ce_schemaid";

    private boolean isKey;

    @Override
    public void configure(Map<String, ?> configs, boolean isKey) {
        this.isKey = isKey;
        super.configure(configs, isKey);
    }

    @Override
    public byte[] fromConnectData(String topic, Schema schema, Object value) {
        // Reverse of wrapValueAndBytes: if the inbound struct is the wrapped
        // shape, hand the parent the original nested record so it can re-encode
        // it as Avro. value_bytes is dropped here; it never round-trips back to
        // the broker.
        if (schema != null && value instanceof Struct) {
            Struct struct = (Struct) value;
            Field nested = schema.field(VALUE_FIELD);
            if (nested != null && nested.schema().type() == Schema.Type.STRUCT) {
                return super.fromConnectData(topic, nested.schema(),
                        struct.getStruct(VALUE_FIELD));
            }
            if (schema.field(VALUE_BYTES_FIELD) != null) {
                // Legacy flat shape: strip value_bytes only, keep the rest.
                SchemaBuilder builder = SchemaBuilder.struct();
                if (schema.name() != null) {
                    builder.name(schema.name());
                }
                for (Field field : schema.fields()) {
                    if (!VALUE_BYTES_FIELD.equals(field.name())) {
                        builder.field(field.name(), field.schema());
                    }
                }
                Schema rebuilt = builder.build();
                Struct rebuiltStruct = new Struct(rebuilt);
                for (Field field : rebuilt.fields()) {
                    rebuiltStruct.put(field.name(), struct.get(field.name()));
                }
                return super.fromConnectData(topic, rebuilt, rebuiltStruct);
            }
        }
        return super.fromConnectData(topic, schema, value);
    }

    @Override
    public SchemaAndValue toConnectData(String topic, byte[] value) {
        SchemaAndValue result = super.toConnectData(topic, value);
        if (result.value() == null || isKey) {
            return result;
        }
        return wrapValueAndBytes(result, value);
    }

    @Override
    public SchemaAndValue toConnectData(String topic, Headers headers, byte[] value) {
        if (value != null && value.length >= 5 && headers != null) {
            byte magicByte = value[0];
            if (magicByte == 0) {
                int schemaId = ByteBuffer.wrap(value, 1, 4).getInt();
                headers.add(SCHEMA_ID_HEADER,
                        String.valueOf(schemaId).getBytes(StandardCharsets.UTF_8));
            }
        }

        SchemaAndValue result;
        try {
            result = super.toConnectData(topic, headers, value);
        } catch (UnsupportedOperationException e) {
            result = super.toConnectData(topic, value);
        }

        if (result.value() == null || isKey) {
            return result;
        }
        return wrapValueAndBytes(result, value);
    }

    /**
     * Wrap the parent's deserialized result so the Iceberg sink sees
     * {@code { value: <original>, value_bytes: <raw bytes> }}. The
     * raw bytes go in as {@link Schema#OPTIONAL_BYTES_SCHEMA} so the
     * Iceberg sink evolves {@code value_bytes} to a {@code binary}
     * column rather than a base64-encoded {@code varchar}.
     * Package-private for unit testing without a schema registry.
     */
    static SchemaAndValue wrapValueAndBytes(SchemaAndValue deserialized, byte[] rawBytes) {
        Schema innerSchema = deserialized.schema();
        Object innerValue = deserialized.value();

        if (innerSchema != null && innerValue instanceof Struct) {
            Schema wrapped = SchemaBuilder.struct()
                    .field(VALUE_FIELD, innerSchema)
                    .field(VALUE_BYTES_FIELD, Schema.OPTIONAL_BYTES_SCHEMA)
                    .build();
            Struct wrappedStruct = new Struct(wrapped)
                    .put(VALUE_FIELD, innerValue)
                    .put(VALUE_BYTES_FIELD, rawBytes);
            return new SchemaAndValue(wrapped, wrappedStruct);
        }
        if (innerValue instanceof Map) {
            // Schemaless path: keep insertion order so downstream SMTs see
            // `value` before `value_bytes` when iterating.
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put(VALUE_FIELD, innerValue);
            wrapped.put(VALUE_BYTES_FIELD, rawBytes);
            return new SchemaAndValue(null, wrapped);
        }
        return deserialized;
    }
}
