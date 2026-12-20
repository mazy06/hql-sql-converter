package shop.repo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import shop.model.*;

public interface OrderRepository extends JpaRepository<PurchaseOrder, Long> {
    @Query("select o from #{#entityName} o join o.customer c where c.status = :status and o.id in :ids")
    List<PurchaseOrder> findByStatus(@Param("status") Customer.Status status, @Param("ids") Collection<Long> ids);

    @Query(value = "select o.* from orders o join customer c on c.id = o.customer_id where c.full_name ilike :name", nativeQuery = true)
    List<PurchaseOrder> searchNative(@Param("name") String name);

    List<PurchaseOrder> findByCustomerStatusAndTotalGreaterThanOrderByOrderedOnDesc(Customer.Status status, BigDecimal total);
    List<PurchaseOrder> findFirst3ByCustomerFullNameContainingIgnoreCaseOrPriorityIsNull(String name);
    List<PurchaseOrder> findByCustomerIdIn(Collection<Long> customers, Pageable page);
    List<PurchaseOrder> findDistinctByProductsLabelStartingWith(@Param("start") String label);
    boolean existsByOrderedOnBetween(LocalDate from, LocalDate to);
    long countByProductsIsEmpty();
    void deleteByCustomer(Customer customer);
    default List<PurchaseOrder> findByNothing() { return List.of(); }
}
