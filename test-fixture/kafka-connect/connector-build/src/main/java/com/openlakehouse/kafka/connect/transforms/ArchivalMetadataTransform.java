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
package com.openlakehouse.kafka.connect.transforms;

import org.apache.kafka.common.config.ConfigDef;
import org.apache.kafka.connect.connector.ConnectRecord;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.apache.kafka.connect.data.Timestamp;
import org.apache.kafka.connect.transforms.Transformation;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * Single Message Transform that adds an archival_metadata nested struct
 * containing a received_at timestamp field with the current time.
 *
 * <p>This transform adds metadata about when the record was processed by Kafka Connect,
 * useful for tracking data lineage and ingestion timing.
 *
 * <p>Configuration:
 * <ul>
 *   <li>{@code field_name} - Name of the top-level field (default: "archival_metadata")</li>
 *   <li>{@code timestamp_field} - Name of the timestamp field within the struct (default: "received_at")</li>
 * </ul>
 *
 * <p>Example output structure:
 * <pre>
 * {
 *   "archival_metadata": {
 *     "received_at": 1234567890000
 *   }
 * }
 * </pre>
 */
public class ArchivalMetadataTransform<R extends ConnectRecord<R>> implements Transformation<R> {

    public static final String FIELD_NAME_CONFIG = "field_name";
    public static final String FIELD_NAME_DEFAULT = "archival_metadata";
    public static final String TIMESTAMP_FIELD_CONFIG = "timestamp_field";
    public static final String TIMESTAMP_FIELD_DEFAULT = "received_at";

    private static final ConfigDef CONFIG_DEF = new ConfigDef()
            .define(FIELD_NAME_CONFIG, ConfigDef.Type.STRING, FIELD_NAME_DEFAULT,
                    ConfigDef.Importance.MEDIUM,
                    "Name of the archival metadata field to add")
            .define(TIMESTAMP_FIELD_CONFIG, ConfigDef.Type.STRING, TIMESTAMP_FIELD_DEFAULT,
                    ConfigDef.Importance.MEDIUM,
                    "Name of the timestamp field within the archival metadata struct");

    private String fieldName;
    private String timestampField;

    @Override
    public void configure(Map<String, ?> configs) {
        Object fieldNameValue = configs.get(FIELD_NAME_CONFIG);
        this.fieldName = fieldNameValue != null ? fieldNameValue.toString() : FIELD_NAME_DEFAULT;

        Object timestampFieldValue = configs.get(TIMESTAMP_FIELD_CONFIG);
        this.timestampField = timestampFieldValue != null ? timestampFieldValue.toString() : TIMESTAMP_FIELD_DEFAULT;
    }

    @Override
    public R apply(R record) {
        if (record.value() == null) {
            return record;
        }

        Object value = record.value();
        Schema valueSchema = record.valueSchema();
        long currentTimestamp = System.currentTimeMillis();

        if (valueSchema != null) {
            // Schema-based record (Struct)
            return applyWithSchema(record, (Struct) value, valueSchema, currentTimestamp);
        } else {
            // Schemaless record (Map)
            return applySchemaless(record, value, currentTimestamp);
        }
    }

    @SuppressWarnings("unchecked")
    private R applySchemaless(R record, Object value, long timestamp) {
        Map<String, Object> valueMap;
        if (value instanceof Map) {
            valueMap = new HashMap<>((Map<String, Object>) value);
        } else {
            // Wrap non-map values
            valueMap = new HashMap<>();
            valueMap.put("value", value);
        }

        // Create nested archival_metadata struct
        Map<String, Object> archivalMetadata = new HashMap<>();
        archivalMetadata.put(timestampField, timestamp);
        valueMap.put(fieldName, archivalMetadata);

        return record.newRecord(
                record.topic(),
                record.kafkaPartition(),
                record.keySchema(),
                record.key(),
                null,
                valueMap,
                record.timestamp()
        );
    }

    private R applyWithSchema(R record, Struct value, Schema valueSchema, long timestamp) {
        // Build archival metadata schema using Kafka Connect Timestamp logical type
        // This maps to Iceberg TimestampType when the target field is timestamptz
        Schema archivalMetadataSchema = SchemaBuilder.struct()
                .name("archival_metadata")
                .field(timestampField, Timestamp.SCHEMA)
                .build();

        // Build new value schema with archival metadata field
        SchemaBuilder newSchemaBuilder = SchemaBuilder.struct()
                .name(valueSchema.name());

        // Copy existing fields
        for (org.apache.kafka.connect.data.Field field : valueSchema.fields()) {
            newSchemaBuilder.field(field.name(), field.schema());
        }

        // Add archival metadata field
        newSchemaBuilder.field(fieldName, archivalMetadataSchema);
        Schema newSchema = newSchemaBuilder.build();

        // Build new value with archival metadata
        Struct newValue = new Struct(newSchema);

        // Copy existing field values
        for (org.apache.kafka.connect.data.Field field : valueSchema.fields()) {
            newValue.put(field.name(), value.get(field));
        }

        // Create archival metadata struct with Date value for Timestamp schema
        Struct archivalMetadata = new Struct(archivalMetadataSchema);
        archivalMetadata.put(timestampField, new Date(timestamp));
        newValue.put(fieldName, archivalMetadata);

        return record.newRecord(
                record.topic(),
                record.kafkaPartition(),
                record.keySchema(),
                record.key(),
                newSchema,
                newValue,
                record.timestamp()
        );
    }

    @Override
    public ConfigDef config() {
        return CONFIG_DEF;
    }

    @Override
    public void close() {
        // Nothing to close
    }
}
