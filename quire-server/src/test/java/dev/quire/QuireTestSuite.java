package dev.quire;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

@Suite(failIfNoTests = false)
@SuiteDisplayName("Quire unit test suite")
@IncludeTags("Normal")
@SelectPackages({"dev.quire"})
@ConfigurationParameter(key = "TestSuite", value = "Normal")
public class QuireTestSuite {
}
