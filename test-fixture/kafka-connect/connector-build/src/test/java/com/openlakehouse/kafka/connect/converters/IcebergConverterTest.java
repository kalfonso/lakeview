/*
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.openlakehouse.kafka.connect.converters;

import org.apache.kafka.connect.data.Field;
import org.apache.kafka.connect.data.Schema;
import org.apache.kafka.connect.data.SchemaAndValue;
import org.apache.kafka.connect.data.SchemaBuilder;
import org.apache.kafka.connect.data.Struct;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the wrap behaviour introduced so the Iceberg sink sees the
 * deserialized Avro record as a nested struct under `value`, with
 * `value_bytes` carrying the raw payload alongside it. Schema evolution
 * downstream then materialises a top-level `value` column rather than
 * flattening every Avro field onto the Iceberg row.
 */
class IcebergConverterTest {

    @Test
    void wrapsStructUnderValueAndAddsValueBytes() {
        Schema avroSchema = SchemaBuilder.struct()
                .name("customers")
                .field("customer_id", Schema.INT64_SCHEMA)
                .field("first_name", Schema.STRING_SCHEMA)
                .build();
        Struct avroStruct = new Struct(avroSchema)
                .put("customer_id", 42L)
                .put("first_name", "ada");
        byte[] rawBytes = new byte[]{0, 0, 0, 0, 7, 1, 2, 3};

        SchemaAndValue wrapped = IcebergConverter.wrapValueAndBytes(
                new SchemaAndValue(avroSchema, avroStruct), rawBytes);

        Schema outSchema = wrapped.schema();
        assertNotNull(outSchema, "wrapped schema must not be null");

        Field valueField = outSchema.field("value");
        assertNotNull(valueField, "top-level `value` field missing");
        assertSame(avroSchema, valueField.schema(),
                "`value` should carry the original Avro schema verbatim");

        Field bytesField = outSchema.field(IcebergConverter.VALUE_BYTES_FIELD);
        assertNotNull(bytesField, "value_bytes field missing");
        assertEquals(Schema.Type.BYTES, bytesField.schema().type(),
                "value_bytes should be BYTES so the Iceberg column is `binary` "
                        + "(not the prior STRING/base64 shape that surfaced as varchar)");
        assertTrue(bytesField.schema().isOptional(),
                "value_bytes should be optional");

        Struct outStruct = (Struct) wrapped.value();
        Struct nested = outStruct.getStruct("value");
        assertEquals(42L, nested.getInt64("customer_id"));
        assertEquals("ada", nested.getString("first_name"));
        assertArrayEquals(rawBytes,
                outStruct.getBytes(IcebergConverter.VALUE_BYTES_FIELD),
                "value_bytes should carry the raw wire-format bytes verbatim");
    }

    @Test
    void doesNotFlattenAvroFieldsAtTopLevel() {
        Schema avroSchema = SchemaBuilder.struct()
                .name("orders")
                .field("order_id", Schema.INT64_SCHEMA)
                .build();
        Struct avroStruct = new Struct(avroSchema).put("order_id", 1L);

        SchemaAndValue wrapped = IcebergConverter.wrapValueAndBytes(
                new SchemaAndValue(avroSchema, avroStruct), new byte[]{0});

        Schema outSchema = wrapped.schema();
        assertEquals(2, outSchema.fields().size(),
                "expected exactly { value, value_bytes } at top level");
        assertEquals("value", outSchema.fields().get(0).name());
        assertEquals(IcebergConverter.VALUE_BYTES_FIELD,
                outSchema.fields().get(1).name());
    }
}
