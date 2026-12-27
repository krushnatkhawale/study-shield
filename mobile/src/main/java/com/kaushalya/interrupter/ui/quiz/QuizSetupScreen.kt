package com.kaushalya.interrupter.ui.quiz

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kaushalya.interrupter.data.QuizLoader
import com.kaushalya.interrupter.data.SessionManager
import com.kaushalya.interrupter.data.StudyContent
import com.kaushalya.interrupter.ui.KidProfileViewModel
import com.kaushalya.interrupter.ui.StudyUiState
import com.kaushalya.interrupter.ui.StudyViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuizSetupScreen(
    onBack: () -> Unit,
    kidViewModel: KidProfileViewModel,
    sessionManager: SessionManager,
    studyViewModel: StudyViewModel
) {
    val context = LocalContext.current
    val kidProfiles by kidViewModel.kidProfiles.collectAsState()
    var selectedKidIndex by remember { mutableIntStateOf(0) }
    var availableQuizzes by remember { mutableStateOf<List<StudyContent>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    // Result of the last Select send (same state Content Selection shows).
    val sendState by studyViewModel.uiState.collectAsState()
    // Drop a result left over from another screen so it is not shown as this screen's result.
    LaunchedEffect(Unit) { studyViewModel.resetState() }

    LaunchedEffect(selectedKidIndex, kidProfiles) {
        if (kidProfiles.isNotEmpty()) {
            loading = true
            error = null
            try {
                val loader = QuizLoader(context)
                val selectedKid = kidProfiles[selectedKidIndex]
                val quizzes = loader.loadQuizzesForGradeRemoteFirst(selectedKid.grade)
                availableQuizzes = quizzes
                sessionManager.selectedKidId = selectedKid.id
            } catch (e: Exception) {
                error = e.message
            }
            loading = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Quiz Setup") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        when {
            kidProfiles.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.ChildCare, null, modifier = Modifier.size(64.dp), tint = Color.Gray)
                        Spacer(modifier = Modifier.height(16.dp))
                        Text("No kid profiles found", fontSize = 18.sp, color = Color.Gray)
                        Text("Add a kid profile first to set up quizzes", fontSize = 14.sp, color = Color.Gray)
                    }
                }
            }
            loading -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
            error != null -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Error: $error", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            availableQuizzes.isEmpty() -> {
                Box(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Quiz, null, modifier = Modifier.size(64.dp), tint = Color.Gray)
                        Spacer(modifier = Modifier.height(16.dp))
                        Text("No quizzes found for ${kidProfiles[selectedKidIndex].grade}", fontSize = 18.sp, color = Color.Gray)
                    }
                }
            }
            else -> {
                Column(modifier = Modifier.fillMaxSize().padding(padding)) {
                    // Kid tabs
                    if (kidProfiles.size > 1) {
                        ScrollableTabRow(
                            selectedTabIndex = selectedKidIndex,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            kidProfiles.forEachIndexed { index, kid ->
                                Tab(
                                    selected = selectedKidIndex == index,
                                    onClick = { selectedKidIndex = index },
                                    text = { Text(kid.name) }
                                )
                            }
                        }
                    }

                    // Quiz list
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(availableQuizzes) { quiz ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3E0))
                            ) {
                                Row(
                                    modifier = Modifier.padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Default.Quiz, null, tint = Color(0xFFFF6B00), modifier = Modifier.size(32.dp))
                                    Spacer(modifier = Modifier.width(16.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(quiz.name, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                        val questionCount = quiz.questions?.size ?: 0
                                        val cat = quiz.category ?: ""
                                        Text("$cat \u2022 $questionCount questions", fontSize = 14.sp, color = Color.Gray)
                                    }
                                    TextButton(onClick = {
                                        val selectedKid = kidProfiles[selectedKidIndex]
                                        sendQuizFromQuizSetup(
                                            quiz = quiz,
                                            selectedKidId = selectedKid.id,
                                            setSelectedKidId = { sessionManager.selectedKidId = it },
                                            startStudySession = { studyViewModel.startStudySession(contentOverride = it) }
                                        )
                                    }) {
                                        Text("Select")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // FEAT-1793560481378: show the outcome of Select on Quiz Setup, so a failed send is not silent.
    when (val state = sendState) {
        is StudyUiState.Success -> {
            AlertDialog(
                onDismissRequest = { studyViewModel.resetState() },
                confirmButton = { Button(onClick = { studyViewModel.resetState() }) { Text("OK") } },
                title = { Text("Session Confirmed") },
                text = { Text(state.message) }
            )
        }
        is StudyUiState.Error -> {
            AlertDialog(
                onDismissRequest = { studyViewModel.resetState() },
                confirmButton = { Button(onClick = { studyViewModel.resetState() }) { Text("OK") } },
                title = { Text("Error") },
                text = { Text(quizSetupVisibleError(state) ?: state.message) }
            )
        }
        is StudyUiState.ConfirmGreetingFallback -> {
            val langLabel = com.kaushalya.interrupter.data.GreetingLanguages.labelOf(state.command.greetingLanguage ?: "en")
            AlertDialog(
                onDismissRequest = { studyViewModel.resetState() },
                title = { Text("Greeting language not supported") },
                text = {
                    Text(
                        "This TV can't speak $langLabel for the end-of-quiz greeting, " +
                            "so it would fall back to English."
                    )
                },
                confirmButton = {
                    Button(onClick = { studyViewModel.confirmGreetingFallback(state, useEnglish = true) }) {
                        Text("Use English instead")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { studyViewModel.confirmGreetingFallback(state, useEnglish = false) }) {
                        Text("Start anyway")
                    }
                }
            )
        }
        else -> {}
    }
}
