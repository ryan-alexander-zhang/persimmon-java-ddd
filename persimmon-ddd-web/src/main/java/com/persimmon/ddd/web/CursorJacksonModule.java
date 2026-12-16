package com.persimmon.ddd.web;

import com.persimmon.ddd.application.Cursor;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.module.SimpleModule;

/** A {@link Cursor} is a plain JSON string on the wire, not an object with a {@code value}. */
public class CursorJacksonModule extends SimpleModule {
  public CursorJacksonModule() {
    super("persimmon-ddd-cursor");
    addSerializer(
        Cursor.class,
        new ValueSerializer<>() {
          @Override
          public void serialize(Cursor value, JsonGenerator gen, SerializationContext context) {
            gen.writeString(value.value());
          }
        });
    addDeserializer(
        Cursor.class,
        new ValueDeserializer<>() {
          @Override
          public Cursor deserialize(JsonParser parser, DeserializationContext context) {
            String value = parser.getValueAsString();
            return value == null || value.isBlank() ? null : new Cursor(value);
          }
        });
  }
}
