package org.grakovne.lissen.common

import com.google.common.base.Strings
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DependencyVersionsTest {
  // org.ow2.asm:asm is KSP-only (moshi-kotlin-codegen); its 9.11.1 force is verified by the
  // Snyk Open Source scan, not by a unit test.
  @Test
  fun `guava is at least 33_8_0 so known vulnerabilities are fixed`() {
    val version = jarVersion(Strings::class.java, "guava")
    assertNotNull(version, "Could not parse Guava version")
    assertTrue(
      isAtLeast(version!!, "33.8.0"),
      "Guava $version is vulnerable; require >= 33.8.0",
    )
  }

  @Test
  fun `objenesis is at least 3_6 so known vulnerabilities are fixed`() {
    val clazz = Class.forName("org.objenesis.Objenesis")
    val version = jarVersion(clazz, "objenesis")
    assertNotNull(version, "Could not parse Objenesis version")
    assertTrue(
      isAtLeast(version!!, "3.6"),
      "Objenesis $version is vulnerable; require >= 3.6",
    )
  }

  private fun jarVersion(
    clazz: Class<*>,
    artifact: String,
  ): String? {
    val location = clazz.protectionDomain?.codeSource?.location ?: return null
    return Regex("""$artifact-(\d+(?:\.\d+)*)(?:-[A-Za-z0-9.+-]+)?\.jar""")
      .find(location.toString())
      ?.groupValues
      ?.get(1)
  }

  private fun numericVersion(version: String): List<Int> = version.substringBefore('-').split('.').map(String::toInt)

  private fun isAtLeast(
    version: String,
    minimum: String,
  ): Boolean {
    val actual = numericVersion(version)
    val required = numericVersion(minimum)
    for (index in 0 until maxOf(actual.size, required.size)) {
      val left = actual.getOrElse(index) { 0 }
      val right = required.getOrElse(index) { 0 }
      if (left != right) return left > right
    }
    return true
  }
}
