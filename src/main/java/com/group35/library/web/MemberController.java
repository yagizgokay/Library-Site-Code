package com.group35.library.web;

import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.Reservation;
import com.group35.library.repo.MemberRepository;
import com.group35.library.service.CatalogQueryService;
import com.group35.library.service.ReservationService;
import java.security.Principal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * "My library" for role MEMBER (UR-04, UR-05, UR-06). The acting member is always the authenticated
 * principal (BR-12, review PR-LIB-23 C-01), never an id taken from the request. Rule rejections are
 * turned into flash messages or error pages by {@link GlobalErrorHandler}.
 */
@Controller
public class MemberController {
    private final MemberRepository members;
    private final CatalogQueryService catalog;
    private final ReservationService reservationService;

    public MemberController(MemberRepository members, CatalogQueryService catalog,
                            ReservationService reservationService) {
        this.members = members;
        this.catalog = catalog;
        this.reservationService = reservationService;
    }

    @GetMapping("/me")
    public String myLibrary(Principal principal, Model model) {
        model.addAttribute("library", catalog.myLibrary(memberId(principal)));
        return "my-library";
    }

    @PostMapping("/me/reservations")
    public String reserve(@RequestParam long itemId, Principal principal, RedirectAttributes flash) {
        Reservation r = reservationService.reserve(itemId, memberId(principal));
        flash.addFlashAttribute("success", "Reserved “" + r.getItem().getTitle() + "”. You are number "
                + catalog.queuePosition(r) + " in the queue.");
        return "redirect:/me";
    }

    @PostMapping("/me/reservations/{id}/cancel")
    public String cancel(@PathVariable long id, Principal principal, RedirectAttributes flash) {
        Reservation r = reservationService.cancel(id, memberId(principal));
        flash.addFlashAttribute("success",
                "Your reservation for “" + r.getItem().getTitle() + "” has been cancelled.");
        return "redirect:/me";
    }

    private long memberId(Principal principal) {
        return members.findByUsername(principal.getName())
                .orElseThrow(() -> new NotFoundException("No member account for the signed-in user"))
                .getId();
    }
}
