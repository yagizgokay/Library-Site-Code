package com.group35.library.repo;

import com.group35.library.domain.Copy;
import com.group35.library.domain.CopyState;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CopyRepository extends JpaRepository<Copy, Long> {
    List<Copy> findByItemId(Long itemId);
    long countByItemIdAndState(Long itemId, CopyState state);
    long countByItemIdAndStateNot(Long itemId, CopyState state);
    Optional<Copy> findByBarcode(String barcode);
    List<Copy> findByItemIdIn(Collection<Long> itemIds);
}
