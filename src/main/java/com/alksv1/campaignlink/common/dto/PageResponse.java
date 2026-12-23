package com.alksv1.campaignlink.common.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "通用分页响应")
public record PageResponse<T>(
        @Schema(description = "当前页数据列表") List<T> items,
        @Schema(description = "当前页码（从 1 开始）", example = "1") int page,
        @Schema(description = "每页条数（范围 1-100）", example = "20") int size,
        @Schema(description = "总记录数", example = "42") long total,
        @Schema(description = "总页数", example = "3") int totalPages
) {

    public static <T> PageResponse<T> of(List<T> items, int page, int size, long total) {
        if (page < 1) {
            throw new IllegalArgumentException("page must be >= 1");
        }
        if (size < 1) {
            throw new IllegalArgumentException("size must be >= 1");
        }
        if (total < 0) {
            throw new IllegalArgumentException("total must be >= 0");
        }
        List<T> safeItems = items == null ? List.of() : List.copyOf(items);
        int totalPages = total == 0 ? 0 : (int) ((total + size - 1) / size);
        return new PageResponse<>(safeItems, page, size, total, totalPages);
    }
}
