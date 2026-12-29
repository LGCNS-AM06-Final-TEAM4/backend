package com.yorijori.catalog.exception;

import java.util.List;

/** 재료사전 파일을 적재할 수 없다. 기존 데이터는 바뀌지 않는다. */
public class IngredientImportException extends RuntimeException {
    private static final int SHOWN = 20;
    private final List<String> errors;

    public IngredientImportException(List<String> errors) {
        super("재료사전을 적재하지 않았습니다. 실패 " + errors.size() + "건: "
                + String.join(" / ", errors.subList(0, Math.min(SHOWN, errors.size())))
                + (errors.size() > SHOWN ? " / 외 " + (errors.size() - SHOWN) + "건" : ""));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() {
        return errors;
    }
}
