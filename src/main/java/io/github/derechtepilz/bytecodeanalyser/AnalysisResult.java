package io.github.derechtepilz.bytecodeanalyser;

import java.util.List;
import java.util.Map;

/**
 * @param incompatibleMethods The methods that are not bytecode compatible
 */
public record AnalysisResult(List<IncompatibleMethod> incompatibleMethods) {

    public record IncompatibleMethod(String name, Map<String, List<String>> usagesByVersion) {}

    public boolean isCompatible() {
        return incompatibleMethods.isEmpty();
    }

}
