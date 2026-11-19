package com.group35.library.web;

import com.group35.library.domain.LibraryException;
import com.group35.library.domain.NotAuthorizedException;
import com.group35.library.domain.NotFoundException;
import com.group35.library.domain.ReservationNotAllowedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Maps {@link LibraryException}s to short, plain-language pages or flash messages (NFR-08, F2-14): no internal
 * codes, no stack traces. NotFound renders the 404 page, NotAuthorized the 403 page; any other rule
 * rejection of a form post goes back to the page the form came from with an {@code error} flash, and
 * of a GET renders a 409 page.
 */
@ControllerAdvice
public class GlobalErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalErrorHandler.class);

    @ExceptionHandler(NotFoundException.class)
    public String notFound(NotFoundException e, HttpServletResponse response, Model model) {
        log.info("{}: {}", e.getCode(), e.getMessage());
        return errorPage(response, model, HttpStatus.NOT_FOUND, "Not found",
                "That title or reservation does not exist.");
    }

    @ExceptionHandler(NotAuthorizedException.class)
    public String notAuthorized(NotAuthorizedException e, HttpServletResponse response, Model model) {
        log.info("{}: {}", e.getCode(), e.getMessage());
        return errorPage(response, model, HttpStatus.FORBIDDEN, "Not allowed",
                "You can only change your own reservations.");
    }

    @ExceptionHandler(LibraryException.class)
    public String ruleRejected(LibraryException e, HttpServletRequest request, HttpServletResponse response,
                               Model model, RedirectAttributes flash) {
        log.info("{}: {}", e.getCode(), e.getMessage());
        String text = rejectionMessage(e);
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return errorPage(response, model, HttpStatus.CONFLICT, "Not possible", text);
        }
        flash.addFlashAttribute("error", text);
        return "redirect:" + backTo(request);
    }

    static String rejectionMessage(LibraryException e) {
        String reason = e.getMessage() == null ? "" : e.getMessage().strip();
        if (!reason.isEmpty() && !reason.endsWith(".")) {
            reason = reason + ".";
        }
        String lead = e instanceof ReservationNotAllowedException
                ? "This title cannot be reserved."
                : "Request rejected.";
        return reason.isEmpty() ? lead : lead + " " + reason;
    }

    /** A fixed, local redirect target derived from the path (never from the Referer header). */
    static String backTo(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.equals("/me/reservations")) {
            String itemId = request.getParameter("itemId");
            return itemId != null && itemId.matches("\\d{1,18}") ? "/catalog/" + itemId : "/catalog";
        }
        return path.startsWith("/me") ? "/me" : "/catalog";
    }

    private static String errorPage(HttpServletResponse response, Model model, HttpStatus status, String title,
                                    String message) {
        response.setStatus(status.value());
        model.addAttribute("status", status.value());
        model.addAttribute("title", title);
        model.addAttribute("friendlyMessage", message);
        return "error";
    }
}
