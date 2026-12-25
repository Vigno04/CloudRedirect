package com.cloudredirect.app.ui.dialogs

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.cloudredirect.app.R
import com.cloudredirect.app.core.OAuthProviderService

@Composable
fun ProviderSetupDialog(
    currentProvider: String,
    isAuthenticated: Boolean = false,
    initialMode: String = "menu",
    lockedToSingleProvider: Boolean = false,
    initialGDriveClientId: String,
    initialGDriveClientSecret: String,
    initialR2: OAuthProviderService.R2Credentials = OAuthProviderService.R2Credentials(),
    initialS3: OAuthProviderService.S3Credentials = OAuthProviderService.S3Credentials(),
    initialWebDav: OAuthProviderService.WebDavCredentials = OAuthProviderService.WebDavCredentials(),
    onDismiss: () -> Unit,
    onSelectGDrive: (String, String) -> Unit,
    onSelectOAuth: (String) -> Unit,
    onSaveR2: (String, String, String, String, String) -> Unit,
    onSaveS3: (String, String, String, String, String, String) -> Unit,
    onSaveWebDav: (String, String, String) -> Unit
) {
    var mode by remember(initialMode) { mutableStateOf(initialMode) }
    var gdClientId by remember { mutableStateOf(initialGDriveClientId) }
    var gdClientSecret by remember { mutableStateOf(initialGDriveClientSecret) }
    var r2Account by remember { mutableStateOf(initialR2.accountId) }
    var r2Key by remember { mutableStateOf(initialR2.accessKeyId) }
    var r2Secret by remember { mutableStateOf(initialR2.secretAccessKey) }
    var r2Bucket by remember { mutableStateOf(initialR2.bucket) }
    var r2Endpoint by remember { mutableStateOf(initialR2.customEndpoint) }
    var s3Endpoint by remember { mutableStateOf(initialS3.endpoint) }
    var s3Region by remember { mutableStateOf(initialS3.region.ifBlank { "us-east-1" }) }
    var s3Bucket by remember { mutableStateOf(initialS3.bucket) }
    var s3Key by remember { mutableStateOf(initialS3.accessKeyId) }
    var s3Secret by remember { mutableStateOf(initialS3.secretAccessKey) }
    var s3Prefix by remember { mutableStateOf(initialS3.keyPrefix) }
    var wdUrl by remember { mutableStateOf(initialWebDav.url) }
    var wdUser by remember { mutableStateOf(initialWebDav.username) }
    var wdPass by remember { mutableStateOf(initialWebDav.password) }

    val dialogTitle = when (mode) {
        "gdrive" -> stringResource(R.string.android_settings_gdrive)
        "onedrive" -> stringResource(R.string.android_settings_one_drive)
        "r2" -> stringResource(R.string.android_settings_r2)
        "s3" -> stringResource(R.string.android_settings_s3)
        "webdav" -> stringResource(R.string.android_settings_web_dav)
        else -> stringResource(R.string.android_transfer_change_provider)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(dialogTitle) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (mode) {
                    "menu" -> {
                        Text(stringResource(R.string.android_active_provider, currentProvider.uppercase()), style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { mode = "gdrive" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_gdrive)) }
                        Button(onClick = { onSelectOAuth("onedrive") }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_one_drive)) }
                        OutlinedButton(onClick = { mode = "r2" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_r2)) }
                        OutlinedButton(onClick = { mode = "s3" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_s3)) }
                        OutlinedButton(onClick = { mode = "webdav" }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.android_provider_web_dav)) }
                    }
                    "gdrive" -> {
                        val dialogCtx = LocalContext.current
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    stringResource(R.string.android_gdrive_clasp_note),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    stringResource(R.string.android_gdrive_create_client_id_title),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    stringResource(R.string.android_gdrive_step1) +
                                        stringResource(R.string.android_gdrive_step2) +
                                        stringResource(R.string.android_gdrive_step3) +
                                        stringResource(R.string.android_gdrive_step4) +
                                        stringResource(R.string.android_gdrive_step5),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(4.dp))
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            val uri = Uri.parse("https://console.cloud.google.com/apis/credentials")
                                            dialogCtx.startActivity(Intent(Intent.ACTION_VIEW, uri))
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.android_open_google_cloud_console))
                                }
                            }
                        }
                        OutlinedTextField(gdClientId, { gdClientId = it }, label = { Text(stringResource(R.string.android_custom_client_id_opt)) }, singleLine = true)
                        OutlinedTextField(
                            gdClientSecret,
                            { gdClientSecret = it },
                            label = { Text(stringResource(R.string.android_custom_client_secret_opt)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                    }
                    "onedrive" -> {
                        Text(
                            stringResource(R.string.android_one_drive_reauth_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    "r2" -> {
                        OutlinedTextField(r2Account, { r2Account = it }, label = { Text(stringResource(R.string.android_r2_account_id)) }, singleLine = true)
                        OutlinedTextField(r2Key, { r2Key = it }, label = { Text(stringResource(R.string.android_access_key_id)) }, singleLine = true)
                        OutlinedTextField(
                            r2Secret,
                            { r2Secret = it },
                            label = { Text(stringResource(R.string.android_secret_access_key)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                        OutlinedTextField(r2Bucket, { r2Bucket = it }, label = { Text(stringResource(R.string.android_bucket)) }, singleLine = true)
                        OutlinedTextField(r2Endpoint, { r2Endpoint = it }, label = { Text(stringResource(R.string.android_custom_endpoint_opt)) }, singleLine = true)
                    }
                    "s3" -> {
                        OutlinedTextField(s3Endpoint, { s3Endpoint = it }, label = { Text(stringResource(R.string.android_s3_endpoint_hint)) }, singleLine = true)
                        OutlinedTextField(s3Region, { s3Region = it }, label = { Text(stringResource(R.string.android_s3_region_hint)) }, singleLine = true)
                        OutlinedTextField(s3Bucket, { s3Bucket = it }, label = { Text(stringResource(R.string.android_bucket)) }, singleLine = true)
                        OutlinedTextField(s3Key, { s3Key = it }, label = { Text(stringResource(R.string.android_access_key_id)) }, singleLine = true)
                        OutlinedTextField(
                            s3Secret,
                            { s3Secret = it },
                            label = { Text(stringResource(R.string.android_secret_access_key)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                        OutlinedTextField(s3Prefix, { s3Prefix = it }, label = { Text(stringResource(R.string.android_key_prefix_opt)) }, singleLine = true)
                    }
                    "webdav" -> {
                        OutlinedTextField(wdUrl, { wdUrl = it }, label = { Text(stringResource(R.string.android_web_dav_url)) }, singleLine = true)
                        OutlinedTextField(wdUser, { wdUser = it }, label = { Text(stringResource(R.string.android_username)) }, singleLine = true)
                        OutlinedTextField(
                            wdPass,
                            { wdPass = it },
                            label = { Text(stringResource(R.string.android_password)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation()
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (mode) {
                "gdrive" -> {
                    val alreadyAuthedSameKey = isAuthenticated &&
                        currentProvider == "gdrive" &&
                        gdClientId.trim() == initialGDriveClientId.trim() &&
                        gdClientSecret.trim() == initialGDriveClientSecret.trim()
                    if (alreadyAuthedSameKey) {
                        OutlinedButton(
                            onClick = { onSelectGDrive(gdClientId, gdClientSecret) }
                        ) { Text(stringResource(R.string.android_switch_account)) }
                    } else {
                        Button(
                            onClick = { onSelectGDrive(gdClientId, gdClientSecret) }
                        ) { Text(stringResource(R.string.android_sign_in_google)) }
                    }
                }
                "onedrive" -> Button(
                    onClick = { onSelectOAuth("onedrive") }
                ) { Text(stringResource(R.string.android_sign_in_one_drive)) }
                "r2" -> Button(
                    enabled = r2Key.isNotBlank() && r2Secret.isNotBlank() && r2Bucket.isNotBlank(),
                    onClick = { onSaveR2(r2Account, r2Key, r2Secret, r2Bucket, r2Endpoint) }
                ) { Text(stringResource(R.string.android_save_r2)) }
                "s3" -> Button(
                    enabled = s3Key.isNotBlank() && s3Secret.isNotBlank() && s3Bucket.isNotBlank(),
                    onClick = { onSaveS3(s3Endpoint, s3Region, s3Bucket, s3Key, s3Secret, s3Prefix) }
                ) { Text(stringResource(R.string.android_save_s3)) }
                "webdav" -> Button(
                    enabled = wdUrl.isNotBlank(),
                    onClick = { onSaveWebDav(wdUrl, wdUser, wdPass) }
                ) { Text(stringResource(R.string.android_save_web_dav)) }
                else -> TextButton(onClick = onDismiss) { Text(stringResource(R.string.android_close)) }
            }
        },
        dismissButton = {
            if (mode != "menu") {
                if (lockedToSingleProvider) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.android_cancel)) }
                } else {
                    TextButton(onClick = { mode = "menu" }) { Text(stringResource(R.string.android_back)) }
                }
            }
        }
    )
}
