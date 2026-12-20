package shop.model;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Entity
@Inheritance(strategy = InheritanceType.SINGLE_TABLE)
@DiscriminatorColumn(name = "kind")
public abstract class Payment { @Id Long id; BigDecimal amount; @ManyToOne @JoinColumn(name = "order_id") PurchaseOrder order; }
