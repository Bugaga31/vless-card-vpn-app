from pathlib import Path
import unittest
import re
ROOT=Path(__file__).resolve().parents[2]/'app/src/main/java/com/vlesscardvpn'
class ForegroundWiring(unittest.TestCase):
 def test_tcp_prefilter_uses_foreground_plan_separately_from_route_limit(self):
  a=(ROOT/'core/Actions.kt').read_text();t=(ROOT/'core/Tester.kt').read_text()
  self.assertTrue(any('Tester.fastFilter(' in line and 'foreground = true' in line for line in a.splitlines()))
  # Raw TCP sockets use the device power plan. The user's route limit applies to full probes.
  compact=re.sub(r'\s+', '', t)
  self.assertIn('limit=ProbeConcurrencyPolicy.tcpWindow(parallel,PhonePower.state.value,foreground)',compact)
  self.assertIn('Semaphore(minOf(32,limit))',compact)
  self.assertIn('Semaphore(ProbeConcurrencyPolicy.tcpWindow(servers.size,plan,foreground))',compact)
  policy=(ROOT/'core/ProbeConcurrencyPolicy.kt').read_text()
  self.assertIn('minOf(requested.coerceAtLeast(1),normalize(selected))',policy)
  self.assertRegex(policy,r'if\s*\(foreground\)\s*plan\.foregroundTcpParallel\s+else\s+plan\.tcpParallel')
 def test_actual_probe_limit_matches_foreground_message(self):
  a=(ROOT/'core/Actions.kt').read_text();t=(ROOT/'core/Tester.kt').read_text()
  self.assertIn('foreground = firstWaveOnly',a);self.assertIn('calls = calls, foreground = foreground',a)
  self.assertIn('ProbeConcurrencyPolicy.limit(parallel,selectedParallel,plan,foreground)',t)
 def test_rescue_has_no_full_catalog_scan_or_two_minute_masks(self):
  a=(ROOT/'core/Actions.kt').read_text().split('suspend fun autoRescue',1)[1].split('\n    }',1)[0]
  self.assertNotIn('doTestAll(',a);self.assertNotIn('doRefresh()',a);self.assertNotIn('120_000',a)
  self.assertRegex(a,r'firstWaveOnly\s*=\s*true')
  self.assertIn('attempted.addAll',a)
 def test_skipped_masks_are_not_failed_servers(self):
  a=(ROOT/'core/Actions.kt').read_text().split('suspend fun doFindMasks',1)[1].split('\n    }',1)[0]
  self.assertRegex(a,r'if\s*\(b\s*==\s*null\)\s*return@forEach')
  self.assertIn('MaskSamplePolicy.unchanged',a)
  self.assertNotIn('copy(realMs = 0',a)
  self.assertIn('kotlinx.coroutines.withTimeoutOrNull',a)
  self.assertNotIn('System.currentTimeMillis() > deadline',a)
 def test_background_reserves_are_wired_and_visible(self):
  a=(ROOT/'core/Actions.kt').read_text();u=(ROOT/'ui/DeviceScreen.kt').read_text()
  self.assertIn('        catalogWave()',a);self.assertIn('checkedAt >= checkedAfter',a)
  self.assertIn('Actions.reserveStatus.collectAsState()',u)
 def test_cloud_intake_is_not_misrepresented_as_connected(self):
  self.assertIn('Приёмник ошибок vless-card-cloud не подключён',(ROOT/'ui/DeviceScreen.kt').read_text())
 def test_tor_one_tap_button_uses_vpn_upstream_preset(self):
  self.assertIn('TorConnectionPolicy.automatic(it)',(ROOT/'ui/TorSettingsCard.kt').read_text())
