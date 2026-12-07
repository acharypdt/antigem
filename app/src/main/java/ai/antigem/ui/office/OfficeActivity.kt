package ai.antigem.ui.office

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import ai.antigem.ui.chat.ChatViewModelHolder

/**
 * The virtual office as its own activity (the Mini Apps pattern): the drawer button opens it directly, so
 * ChatScreen — the app's biggest composable, where a D8/ART verifier bug made startup crash with a
 * VerifyError — stays completely untouched by office code. Opening a role agent's chat here starts it on the
 * shared ChatViewModel and finishes back to the main window, which then shows that chat.
 */
class OfficeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Idempotent (guarded inside); MainActivity normally did these already, this covers a cold start here.
        ai.antigem.data.office.RoleAgentStore.init(this)
        ai.antigem.data.office.OfficeTasks.init(this)
        ai.antigem.data.office.MeetingVoice.init(this)
        ai.antigem.data.context.GlobalContext.init(this)
        setContent {
            ai.antigem.theme.GeminiTheme {
                Surface(Modifier.fillMaxSize()) {
                    OfficeScreen(
                        onClose = { finish() },
                        onOpenChat = { role ->
                            ChatViewModelHolder.get(application).startChatWithRoleAgent(role)
                            finish()
                        }
                    )
                }
            }
        }
    }
}
