package com.group35.library.repo;

import com.group35.library.domain.Item;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ItemRepository extends JpaRepository<Item, Long> {
    List<Item> findByTitleContainingIgnoreCaseOrAuthorContainingIgnoreCaseOrIsbnContaining(
            String title, String author, String isbn);

    /**
     * BR-08: {@code SELECT ... FOR UPDATE} on the Item row. Serialises the queue operations of one item
     * (return, hold expiry, cancel, reserve); the lock is held until the surrounding transaction ends.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from Item i where i.id = :id")
    Optional<Item> findByIdForUpdate(@Param("id") Long id);
    List<Item> findAllByOrderByTitleAsc();
}
