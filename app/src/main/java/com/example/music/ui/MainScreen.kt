package com.example.music.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
fun MainScreen(viewModel: MainViewModel = viewModel()) {
    val fileList = viewModel.fileList
    val uiState by viewModel.uiState.collectAsState()
    val isAutoConvertEnabled by viewModel.isAutoConvertEnabled.collectAsState()
    val isAutoSeparateEnabled by viewModel.isAutoSeparateEnabled.collectAsState()
    val context = LocalContext.current

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            viewModel.setDirectory(uri)
        }
    }

    // Permission Request for Notifications
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (!isGranted) {
             // Optionally show rationale
        }
    }

    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (androidx.core.content.ContextCompat.checkSelfPermission(
                    context, 
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text(text = "NCM 音乐转换器", style = MaterialTheme.typography.headlineMedium)
        
        Spacer(modifier = Modifier.height(16.dp))
        
        // File Count Status
        Text(text = uiState, style = MaterialTheme.typography.bodyMedium)
        
        // Processing Status (separate bar)
        val processStatus by viewModel.processStatus.collectAsState()
        if (processStatus.isNotEmpty()) {
            Text(
                text = processStatus, 
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        
        Spacer(modifier = Modifier.height(8.dp))

        // Auto Convert Toggle
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("自动 NCM 转换", modifier = Modifier.weight(1f))
            Switch(
                checked = isAutoConvertEnabled,
                onCheckedChange = { viewModel.toggleAutoConvert(it) }
            )
        }

        // Auto Separate Toggle
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("自动人声分离 (MDX-Net)", modifier = Modifier.weight(1f))
            Switch(
                checked = isAutoSeparateEnabled,
                onCheckedChange = { viewModel.toggleAutoSeparate(it) }
            )
        }
        
        Spacer(modifier = Modifier.height(8.dp))
        
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { launcher.launch(null) }) {
                Text("选择文件夹")
            }
            
            if (!isAutoConvertEnabled) {
                Button(onClick = { viewModel.startConversion() }) {
                    Text("开始转换")
                }
            }
        } 
        
        Spacer(modifier = Modifier.height(8.dp))
        
        if (isAutoConvertEnabled || isAutoSeparateEnabled) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "自动运行模式已开启。\n应用启动时将自动在后台扫描并处理文件。\n您可以随时关闭此模式以手动操作。",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
        
        Text(text = "状态: $uiState", modifier = Modifier.padding(vertical = 8.dp))
        
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(fileList) { item ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = item.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = item.status, 
                                style = MaterialTheme.typography.bodySmall, 
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                        
                        // Only show generate accompaniment button if Auto Separate is OFF
                        if (!isAutoSeparateEnabled) {
                            if (item.status.contains("完成") || item.status.contains("已存在")) {
                                Button(
                                    onClick = { viewModel.generateAccompaniment(item) },
                                    modifier = Modifier.padding(start = 8.dp)
                                ) {
                                    Text("生成伴奏")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
