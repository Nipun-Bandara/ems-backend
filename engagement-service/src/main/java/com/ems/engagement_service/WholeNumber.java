package com.ems.engagement_service;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.exc.MismatchedInputException;

/** Rejects 50.5, "50" and similar instead of letting Jackson coerce them to an int. */
public class WholeNumber extends ValueDeserializer<Integer> {
    @Override
    public Integer deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT)
            throw MismatchedInputException.from(parser, Integer.class, "A whole number is required");
        return parser.getIntValue();
    }
}
