package com.foliotrack.dto;

// sql is returned for transparency, so the user (or a reviewer) can check what the answer is based on.
// It is null when the question was outside what the views can answer and no query was run.
// truncated is true when the result was cut off (more than 100 rows, or more data than the size cap): rowCount and
// the answer then cover only the first part of the result, and the answer says so.
public record AskResponse(
        String question,
        String sql,
        int rowCount,
        boolean truncated,
        String answer) {
}
