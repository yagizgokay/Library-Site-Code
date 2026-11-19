package com.group35.library.web;

import com.group35.library.service.CatalogQueryService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

/** UR-01 / SR-18 catalogue search and item page; shows state and due dates, never the holder (SR-15). */
@Controller
public class CatalogController {
    private final CatalogQueryService catalog;

    public CatalogController(CatalogQueryService catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/catalog")
    public String search(@RequestParam(name = "q", required = false) String q, Model model) {
        model.addAttribute("q", q == null ? "" : q.trim());
        model.addAttribute("entries", catalog.search(q));
        return "catalog";
    }

    @GetMapping("/catalog/{itemId}")
    public String item(@PathVariable long itemId, Model model) {
        model.addAttribute("detail", catalog.item(itemId));
        return "item";
    }
}
