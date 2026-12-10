package com.qai.common.web;

import java.util.List;
import java.util.function.Function;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

/** Paged list response used by every collection endpoint. Page numbers start at 0; size is capped. */
public record PageResponse<T>(List<T> items, int page, int size, long total) {
    public static final int MAX_SIZE = 100;

    public static PageRequest request(Integer page, Integer size, Sort sort) {
        int p = page == null || page < 0 ? 0 : page;
        int s = size == null || size < 1 ? 20 : Math.min(size, MAX_SIZE);
        return PageRequest.of(p, s, sort);
    }

    public static <E, T> PageResponse<T> of(
        Page<E> page,
        Function<E, T> mapper
    ) {
        return new PageResponse<>(
            page.getContent().stream().map(mapper).toList(),
            page.getNumber(),
            page.getSize(),
            page.getTotalElements()
        );
    }
}
