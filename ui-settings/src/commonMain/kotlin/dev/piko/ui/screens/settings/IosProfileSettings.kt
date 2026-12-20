package dev.piko.ui.screens.settings

import androidx.compose.runtime.Composable
import dev.piko.ui.LocalRootSnackbar
import dev.piko.ui.navigation.Screen

/** 共用原设置页的匹配规则、权限判断和保存逻辑。 */
enum class IosSettingsGroup {
    Browse, Transfer, Storage, Network, About;

    @Composable
    fun matches(query: String): Boolean = when (this) {
        Browse -> hasBrowseSectionMatches(query) || hasSavingSectionMatches(query)
        Transfer -> hasTransferSectionMatches(query)
        Storage -> hasStorageSectionMatches(query)
        Network -> hasNetworkSectionMatches(query) || hasDataSectionMatches(query)
        About -> hasAboutSectionMatches(query)
    }
}

@Composable
fun IosProfileSettings(
    group: IosSettingsGroup,
    openPane: (Screen) -> Unit,
    playCached: (String, String) -> Unit,
    query: String = "",
) {
    val messages = LocalRootSnackbar.current
    val position: (SettingsSection, Int) -> Unit = { _, _ -> }
    when (group) {
        IosSettingsGroup.Browse -> {
            BrowseSettingsSection(query, SettingsSection.Browse, position)
            if (hasSavingSectionMatches(query)) SavingSettingsSection(query, SettingsSection.Saving, position, messages)
        }
        IosSettingsGroup.Transfer -> TransferSettingsSection(query, SettingsSection.Transfer, position)
        IosSettingsGroup.Storage -> StorageSettingsSection(query, SettingsSection.Storage, position, messages, playCached)
        IosSettingsGroup.Network -> {
            NetworkSettingsSection(query, SettingsSection.Network, position)
            SyncAndDataSettingsSection(query, SettingsSection.Data, position, { openPane(Screen.WebDav) }, messages)
        }
        IosSettingsGroup.About -> AboutSection(messages)
    }
}
