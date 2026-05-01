/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.openlakehouse.kafka.connect.converters;

import io.confluent.connect.avro.AvroConverter;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaAndValue;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * A Kafka Connect converter for Iceberg that extends AvroConverter and captures
 * raw bytes and schema ID.
 *
 * <p>This converter extends the Confluent AvroConverter and:
 * <ul>
 *   <li>Adds {@code value_bytes} field containing the raw message bytes (base64 encoded)</li>
 *   <li>Adds {@code ce_schemaid} header containing the schema ID (CloudEvents style)</li>
 * </ul>
 *
 * <p>Configuration: Uses all standard AvroConverter configuration options including:
 * <ul>
 *   <li>{@code schema.registry.url} - The Schema Registry URL</li>
 * </ul>
 *
 * <p>The Confluent Schema Registry wire format is:
 * <ul>
 *   <li>Byte 0: Magic byte (always 0)</li>
 *   <li>Bytes 1-4: Schema ID (big-endian 4-byte integer)</li>
 *   <li>Bytes 5+: Avro binary data</li>
 * </ul>
 */
public class IcebergConverter extends AvroConverter {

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
        // For serialization, strip the value_bytes field if present and delegate to parent
        if (schema != null && value instanceof Struct) {
            Struct struct = (Struct) value;
            if (schema.field(VALUE_BYTES_FIELD) != null) {
                // Create a new schema without value_bytes
                SchemaBuilder newSchemaBuilder = SchemaBuilder.struct();
                if (schema.name() != null) {
                    newSchemaBuilder.name(schema.name());
                }
                for (org.apache.kafka.connect.data.Field field : schema.fields()) {
                    if (!VALUE_BYTES_FIELD.equals(field.name())) {
                        newSchemaBuilder.field(field.name(), field.schema());
                    }
                }
                Schema newSchema = newSchemaBuilder.build();

                // Create new struct without value_bytes
                Struct newStruct = new Struct(newSchema);
                for (org.apache.kafka.connect.data.Field field : newSchema.fields()) {
                    newStruct.put(field.name(), struct.get(field.name()));
                }
                return super.fromConnectData(topic, newSchema, newStruct);
            }
        }
        return super.fromConnectData(topic, schema, value);
    }

    @Override
    public SchemaAndValue toConnectData(String topic, byte[] value) {
        // Call parent converter first
        SchemaAndValue result = super.toConnectData(topic, value);

        if (result.value() == null || isKey) {
            return result;
        }

        // Encode raw bytes as base64
        String valueBytesBase64 = value != null ? Base64.getEncoder().encodeToString(value) : null;

        Schema originalSchema = result.schema();
        Object originalValue = result.value();

        if (originalSchema != null && originalValue instanceof Struct) {
            // Schema-based: add value_bytes field to the schema and struct
            Struct originalStruct = (Struct) originalValue;

            // Build new schema with value_bytes field
            SchemaBuilder newSchemaBuilder = SchemaBuilder.struct();
            if (originalSchema.name() != null) {
                newSchemaBuilder.name(originalSchema.name());
            }

            // Copy existing fields
            for (org.apache.kafka.connect.data.Field field : originalSchema.fields()) {
                newSchemaBuilder.field(field.name(), field.schema());
            }

            // Add value_bytes field
            newSchemaBuilder.field(VALUE_BYTES_FIELD, Schema.OPTIONAL_STRING_SCHEMA);
            Schema newSchema = newSchemaBuilder.build();

            // Build new struct with value_bytes
            Struct newStruct = new Struct(newSchema);
            for (org.apache.kafka.connect.data.Field field : originalSchema.fields()) {
                newStruct.put(field.name(), originalStruct.get(field));
            }
            newStruct.put(VALUE_BYTES_FIELD, valueBytesBase64);

            return new SchemaAndValue(newSchema, newStruct);
        } else if (originalValue instanceof Map) {
            // Schemaless: add value_bytes to the map
            @SuppressWarnings("unchecked")
            Map<String, Object> originalMap = (Map<String, Object>) originalValue;
            Map<String, Object> newMap = new HashMap<>(originalMap);
            newMap.put(VALUE_BYTES_FIELD, valueBytesBase64);
            return new SchemaAndValue(null, newMap);
        }

        return result;
    }

    @Override
    public SchemaAndValue toConnectData(String topic, Headers headers, byte[] value) {
        // Extract and add schema ID to headers before processing
        if (value != null && value.length >= 5 && headers != null) {
            byte magicByte = value[0];
            if (magicByte == 0) {
                // Confluent Schema Registry wire format
                int schemaId = ByteBuffer.wrap(value, 1, 4).getInt();
                headers.add(SCHEMA_ID_HEADER, String.valueOf(schemaId).getBytes(StandardCharsets.UTF_8));
            }
        }

        // Call parent's toConnectData with headers if available, otherwise fall back
        SchemaAndValue result;
        try {
            result = super.toConnectData(topic, headers, value);
        } catch (UnsupportedOperationException e) {
            // Fall back to version without headers
            result = super.toConnectData(topic, value);
        }

        if (result.value() == null || isKey) {
            return result;
        }

        // Encode raw bytes as base64
        String valueBytesBase64 = value != null ? Base64.getEncoder().encodeToString(value) : null;

        Schema originalSchema = result.schema();
        Object originalValue = result.value();

        if (originalSchema != null && originalValue instanceof Struct) {
            // Schema-based: add value_bytes field to the schema and struct
            Struct originalStruct = (Struct) originalValue;

            // Build new schema with value_bytes field
            SchemaBuilder newSchemaBuilder = SchemaBuilder.struct();
            if (originalSchema.name() != null) {
                newSchemaBuilder.name(originalSchema.name());
            }

            // Copy existing fields
            for (org.apache.kafka.connect.data.Field field : originalSchema.fields()) {
                newSchemaBuilder.field(field.name(), field.schema());
            }

            // Add value_bytes field
            newSchemaBuilder.field(VALUE_BYTES_FIELD, Schema.OPTIONAL_STRING_SCHEMA);
            Schema newSchema = newSchemaBuilder.build();

            // Build new struct with value_bytes
            Struct newStruct = new Struct(newSchema);
            for (org.apache.kafka.connect.data.Field field : originalSchema.fields()) {
                newStruct.put(field.name(), originalStruct.get(field));
            }
            newStruct.put(VALUE_BYTES_FIELD, valueBytesBase64);

            return new SchemaAndValue(newSchema, newStruct);
        } else if (originalValue instanceof Map) {
            // Schemaless: add value_bytes to the map
            @SuppressWarnings("unchecked")
            Map<String, Object> originalMap = (Map<String, Object>) originalValue;
            Map<String, Object> newMap = new HashMap<>(originalMap);
            newMap.put(VALUE_BYTES_FIELD, valueBytesBase64);
            return new SchemaAndValue(null, newMap);
        }

        return result;
    }
}
