package com.lynn.gateway.billing;

import com.lynn.gateway.domain.Account;
import com.lynn.gateway.domain.ModelPrice;

/** 一次请求的计费依据，在发往上游之前就确定下来。 */
public record Quote(Account account, ModelPrice price) {}
