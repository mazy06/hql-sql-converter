package shop.model;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Needs a collaborator, like a converter managed by Spring. */
@Converter
public class PriorityConverter implements AttributeConverter<Priority, String> {
    private final Clock clock;
    public PriorityConverter(Clock clock) { this.clock = Objects.requireNonNull(clock); }
    public String convertToDatabaseColumn(Priority p) { return p == null ? null : p == Priority.HIGH ? "H" : "L"; }
    public Priority convertToEntityAttribute(String s) { return s == null ? null : s.equals("H") ? Priority.HIGH : Priority.LOW; }
}
