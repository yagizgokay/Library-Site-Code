package com.group35.library.domain;

import jakarta.persistence.*;

/** Bibliographic record (a title). Physical copies are {@link Copy}. */
@Entity
@Table(name = "items")
public class Item {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false, unique = true, length = 20)
    private String isbn;
    @Column(nullable = false)
    private String title;
    @Column(nullable = false)
    private String author;
    @Column(nullable = false, length = 60)
    private String category;
    @Column(name = "publication_year")
    private Integer publicationYear;

    protected Item() { }

    public Item(String isbn, String title, String author, String category, Integer publicationYear) {
        this.isbn = isbn;
        this.title = title;
        this.author = author;
        this.category = category;
        this.publicationYear = publicationYear;
    }

    public Long getId() { return id; }
    public String getIsbn() { return isbn; }
    public String getTitle() { return title; }
    public String getAuthor() { return author; }
    public String getCategory() { return category; }
    public Integer getPublicationYear() { return publicationYear; }
}
