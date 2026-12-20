package shop.model;

import javax.persistence.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Entity
public class Product { @Id @org.hibernate.annotations.Type(type = "pg-uuid") UUID id; String label; BigDecimal unitPrice; }
