package shop.model;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Entity
public class Customer {
    public enum Status { ACTIVE, BLOCKED }
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) Long id;
    String fullName;
    @Enumerated(EnumType.STRING) Status status;
    boolean vip;
    LocalDateTime createdAt;
    @Embedded Address address;
    @ElementCollection @CollectionTable(name = "customer_tags", joinColumns = @JoinColumn(name = "customer_id")) @Column(name = "tag") Set<String> tags;
    @OneToMany(mappedBy = "customer") List<PurchaseOrder> orders;
}
