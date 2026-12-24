package com.processing.e2e.practice7;

import org.testng.IMethodInstance;
import org.testng.IMethodInterceptor;
import org.testng.ITestContext;

import java.util.Comparator;
import java.util.List;

public class ScenarioOrder implements IMethodInterceptor {
    @Override
    public List<IMethodInstance> intercept(List<IMethodInstance> methods, ITestContext context) {
        Comparator<IMethodInstance> order = Comparator.comparing(item -> item.getMethod().getMethodName());
        if (Boolean.parseBoolean(System.getenv("E2E_REVERSE_ORDER"))) {
            order = order.reversed();
        }
        return methods.stream().sorted(order).toList();
    }
}
