package shop.model;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Entity
public class Product { @Id  UUID id; String label; BigDecimal unitPrice; }
