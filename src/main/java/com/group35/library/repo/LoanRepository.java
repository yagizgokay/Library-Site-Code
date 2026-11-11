package com.group35.library.repo;

import com.group35.library.domain.Loan;
import com.group35.library.domain.LoanStatus;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LoanRepository extends JpaRepository<Loan, Long> {
    long countByMemberIdAndStatus(Long memberId, LoanStatus status);
    Optional<Loan> findByCopyIdAndStatus(Long copyId, LoanStatus status);
    List<Loan> findByMemberIdOrderByLoanedAtDesc(Long memberId);
    List<Loan> findByStatusOrderByDueAtAsc(LoanStatus status);
    boolean existsByMemberIdAndCopyItemIdAndStatus(Long memberId, Long itemId, LoanStatus status);
    List<Loan> findByCopyItemIdInAndStatus(Collection<Long> itemIds, LoanStatus status);
}
