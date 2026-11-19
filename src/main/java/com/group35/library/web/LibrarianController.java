package com.group35.library.web;

import com.group35.library.domain.Copy;
import com.group35.library.domain.LibraryException;
import com.group35.library.domain.Loan;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.domain.WithdrawalReason;
import com.group35.library.repo.MemberRepository;
import com.group35.library.service.CopyAdminService;
import com.group35.library.service.DeskQueryService;
import com.group35.library.service.LoanService;
import com.group35.library.service.ReservationService;
import com.group35.library.service.ReturnService;
import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Circulation desk for role LIBRARIAN (LIB-32b; UR-02, UR-03, UR-07, UR-08). Access is restricted to
 * LIBRARIAN by {@code SecurityConfig} ({@code /librarian/**}, SR-14). Every post follows
 * Post/Redirect/Get with a short flash message; rule rejections show the SRS sentence (NFR-08, RC-34).
 * Members are identified by username (RC-37). Librarians may see member names (BR-12 limits members only).
 */
@Controller
@RequestMapping("/librarian")
public class LibrarianController {
    private static final Logger log = LoggerFactory.getLogger(LibrarianController.class);

    private final LoanService loanService;
    private final ReturnService returnService;
    private final CopyAdminService copyAdminService;
    private final ReservationService reservationService;
    private final DeskQueryService desk;
    private final MemberRepository members;

    public LibrarianController(LoanService loanService, ReturnService returnService,
                               CopyAdminService copyAdminService, ReservationService reservationService,
                               DeskQueryService desk, MemberRepository members) {
        this.loanService = loanService;
        this.returnService = returnService;
        this.copyAdminService = copyAdminService;
        this.reservationService = reservationService;
        this.desk = desk;
        this.members = members;
    }

    /**
     * Desk page. With {@code barcode} and {@code username} it shows the SR-17 confirmation (member full
     * name and item title) with the confirm button focused, so a loan is: scan, type username + Enter,
     * Enter (NFR-03, NFR-04). {@code focus} keeps the cursor in the return or withdraw field after a post.
     */
    @GetMapping
    public String desk(@RequestParam(required = false) String barcode,
                       @RequestParam(required = false) String username,
                       @RequestParam(required = false) String focus, Model model) {
        if (StringUtils.hasText(barcode) && StringUtils.hasText(username)) {
            try {
                model.addAttribute("preview", desk.preview(barcode, username));
            } catch (LibraryException e) {
                model.addAttribute("error", e.getMessage());
            }
            model.addAttribute("barcode", barcode.strip());
            model.addAttribute("username", username.strip());
        }
        model.addAttribute("focus", focus == null ? "lend" : focus);
        model.addAttribute("reasons", WithdrawalReason.values());
        return "librarian/desk";
    }

    @PostMapping("/loans")
    public String lend(@RequestParam String barcode, @RequestParam String username, RedirectAttributes flash) {
        Loan loan = loanService.lendAtDesk(barcode, username);
        flash.addFlashAttribute("success", "Lent “" + loan.getCopy().getItem().getTitle() + "” ("
                + loan.getCopy().getBarcode() + ") to " + loan.getMember().getFullName()
                + ". Due back on " + DisplayFormat.day(loan.getDueAt()) + ".");
        return "redirect:/librarian";
    }

    /** SRS §7.2 output: who returned it and where the copy goes now (shelf or hold shelf for a member). */
    @PostMapping("/returns")
    public String returnCopy(@RequestParam String barcode, RedirectAttributes flash) {
        Loan loan = returnService.returnByBarcode(barcode);
        String code = loan.getCopy().getBarcode();
        String where = desk.holdForCopy(code)
                .map(h -> "Place it on the hold shelf for " + h.memberName() + " until "
                        + DisplayFormat.dayTime(h.holdUntil()) + ".")
                .orElse("Place it back on the shelf.");
        flash.addFlashAttribute("success", "Returned “" + loan.getCopy().getItem().getTitle() + "” (" + code
                + ") from " + loan.getMember().getFullName() + ". " + where);
        return "redirect:/librarian?focus=return";
    }

    @PostMapping("/withdrawals")
    public String withdraw(@RequestParam String barcode, @RequestParam(required = false) WithdrawalReason reason,
                           RedirectAttributes flash) {
        Copy copy = copyAdminService.withdrawByBarcode(barcode, reason);
        flash.addFlashAttribute("success", "Withdrew " + copy.getBarcode() + " (“" + copy.getItem().getTitle()
                + "”). Reason: " + reasonLabel(copy.getWithdrawalReason()) + ".");
        return "redirect:/librarian?focus=withdraw";
    }

    @GetMapping("/loans")
    public String loans(Model model) {
        model.addAttribute("loans", desk.activeLoans());
        return "librarian/loans";
    }

    /** SR-16 hold shelf (expiry runs first) and the WAITING list, both with a cancel action (SR-13). */
    @GetMapping("/holds")
    public String holds(Model model) {
        model.addAttribute("holds", desk.holdShelf());
        model.addAttribute("waiting", desk.waitingReservations());
        return "librarian/holds";
    }

    /** BR-10 / SR-13: a librarian may cancel any WAITING or READY reservation ("cancelled by the library"). */
    @PostMapping("/reservations/{id}/cancel")
    public String cancel(@PathVariable long id, Principal principal, RedirectAttributes flash) {
        long librarianId = members.findByUsername(principal.getName())
                .orElseThrow(() -> new NotFoundException("No member account for the signed-in user"))
                .getId();
        Reservation r = reservationService.cancel(id, librarianId);
        flash.addFlashAttribute("success", "Cancelled the reservation of " + r.getMember().getFullName()
                + " for “" + r.getItem().getTitle() + "”.");
        return "redirect:/librarian/holds";
    }

    /**
     * Desk rejections: the SRS sentence as a flash message, back to the page the form came from; nothing
     * was changed (each service rejects before it writes). Takes precedence over {@link GlobalErrorHandler}.
     */
    @ExceptionHandler(LibraryException.class)
    public String rejected(LibraryException e, HttpServletRequest request, RedirectAttributes flash) {
        log.info("desk {} rejected: {}: {}", request.getRequestURI(), e.getCode(), e.getMessage());
        flash.addFlashAttribute("error", "Not done. " + e.getMessage());
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.startsWith("/librarian/reservations")) {
            return "redirect:/librarian/holds";
        }
        if (path.equals("/librarian/returns")) {
            return "redirect:/librarian?focus=return";
        }
        if (path.equals("/librarian/withdrawals")) {
            return "redirect:/librarian?focus=withdraw";
        }
        return "redirect:/librarian";
    }

    private static String reasonLabel(WithdrawalReason reason) {
        String name = reason.name().toLowerCase(Locale.ENGLISH);
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
