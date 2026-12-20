package shop.model;

import javax.persistence.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Entity
@DiscriminatorValue("TRANSFER")
public class TransferPayment extends Payment { String iban; }
