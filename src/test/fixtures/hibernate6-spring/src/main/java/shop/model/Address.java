package shop.model;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Embeddable
public class Address { String city; @Column(name = "zip") String postalCode; }
