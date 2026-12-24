package com.yorijori.preference.service;

import com.yorijori.preference.domain.WishProduct;
import java.util.List;
import java.util.Map;

public interface WishProducts {
    Map<String,WishProduct> lookup(List<String> ids);
}
