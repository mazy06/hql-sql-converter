package shop.model;

import javax.persistence.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Entity
@DiscriminatorValue("CARD")
public class CardPayment extends Payment { String lastDigits; }
