package echo.music.iad1tya.utils

import android.content.ComponentName
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class IconUtilsTest {
  @Test
  fun onlyDefaultKdMusicIconRemains() {
    // Alternate upstream icons were removed in the KD Music icon cleanup;
    // only the default KD Music launcher icon exists.
    assertEquals(listOf(AppIconType.DEFAULT), AppIconType.entries)
    assertEquals(0, AppIconType.DEFAULT.value)

    val values = AppIconType.entries.map { it.value }
    assertEquals(values.size, values.toSet().size)
  }

  @Test
  fun setIconDefaultIsNoOp() {
    val context = RuntimeEnvironment.getApplication()
    val pm = context.packageManager
    val alias = ComponentName(context, "echo.music.iad1tya.MainActivityAlias")
    val stateBefore = pm.getComponentEnabledSetting(alias)

    IconUtils.setIcon(context, AppIconType.DEFAULT)

    assertEquals(stateBefore, pm.getComponentEnabledSetting(alias))
    assertEquals(
      PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
      pm.getComponentEnabledSetting(alias),
    )
  }
}
