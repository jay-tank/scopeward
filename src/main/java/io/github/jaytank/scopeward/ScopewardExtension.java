package io.github.jaytank.scopeward;

import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.junit.jupiter.api.extension.ExtensionContext.Store;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;
import org.junit.jupiter.api.extension.ParameterResolver;

/**
 * JUnit 5 extension that resolves a fresh {@link Scopeward} fixture per test method.
 * Register it with {@code @ExtendWith(ScopewardExtension.class)} and declare a
 * {@link Scopeward} parameter on any {@code @Test} method.
 */
public final class ScopewardExtension implements ParameterResolver {

    private static final Namespace NAMESPACE = Namespace.create(ScopewardExtension.class);

    @Override
    public boolean supportsParameter(ParameterContext parameterContext, ExtensionContext extensionContext)
            throws ParameterResolutionException {
        return parameterContext.getParameter().getType() == Scopeward.class;
    }

    @Override
    public Object resolveParameter(ParameterContext parameterContext, ExtensionContext extensionContext)
            throws ParameterResolutionException {
        Store store = extensionContext.getStore(NAMESPACE);
        return store.getOrComputeIfAbsent(
                extensionContext.getRequiredTestMethod(),
                key -> new Scopeward(),
                Scopeward.class);
    }
}
