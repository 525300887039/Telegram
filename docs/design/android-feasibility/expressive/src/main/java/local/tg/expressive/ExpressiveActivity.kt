package local.tg.expressive

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

class ExpressiveActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("expressive", MODE_PRIVATE) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { Study() }
    }

    @OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
    @Composable private fun Study() {
        var dark by rememberSaveable { mutableStateOf(prefs.getBoolean("dark", false)) }
        LaunchedEffect(dark) {
            val bars = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
            enableEdgeToEdge(statusBarStyle=bars, navigationBarStyle=bars)
        }
        var chat by rememberSaveable { mutableStateOf(false) }
        var draft by rememberSaveable { mutableStateOf(prefs.getString("draft", "") ?: "") }
        var reply by rememberSaveable { mutableStateOf(prefs.getBoolean("reply", false)) }
        // ponytail: bounded local study history; real integration must use Telegram message storage.
        var sent by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
        var unread by rememberSaveable { mutableStateOf(false) }
        var query by rememberSaveable { mutableStateOf("") }
        val listState = rememberLazyListState()
        val chatState = rememberLazyListState()
        val scope = rememberCoroutineScope()
        val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        BackHandler(enabled = chat && !imeVisible) { chat = false }
        fun saveDraft(value: String) { draft = value; prefs.edit().putString("draft", value).apply() }
        val palette = if (dark) darkColorScheme(primary=Color(0xFFD0BCFF), primaryContainer=Color(0xFF4F378B), secondaryContainer=Color(0xFF4A4458), background=Color(0xFF141218), surface=Color(0xFF141218))
            else lightColorScheme(primary=Color(0xFF6750A4), primaryContainer=Color(0xFFEADDFF), secondaryContainer=Color(0xFFE8DEF8), background=Color(0xFFFEF7FF), surface=Color(0xFFFEF7FF))
        MaterialExpressiveTheme(colorScheme=palette) {
            Scaffold(
                topBar={ TopAppBar(title={ Column { Text(if(chat) "林晓" else "消息", fontWeight=FontWeight.Bold); Text(if(chat) "在线" else "让交流更从容", style=MaterialTheme.typography.labelMedium) } },
                    navigationIcon={if(chat) TextButton(onClick={chat=false}) {Text("返回")}},
                    actions={TextButton(onClick={dark=!dark;prefs.edit().putBoolean("dark",dark).apply()}){Text(if(dark) "浅色" else "深色")}}) },
                bottomBar = {
                    if (!chat) NavigationBar {
                        listOf("消息", "联系人", "设置").forEach { label ->
                            NavigationBarItem(selected=label=="消息", onClick={}, enabled=label=="消息",
                                icon={Text(if(label=="消息") "●" else "○")}, label={Text(label)})
                        }
                    }
                },
                containerColor=MaterialTheme.colorScheme.background
            ) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
                    if(!chat) {
                        OutlinedTextField(query,{query=it},Modifier.fillMaxWidth().padding(horizontal=16.dp),placeholder={Text("搜索会话")},singleLine=true,shape=RoundedCornerShape(28.dp))
                        Row(Modifier.padding(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            FilterChip(!unread,{unread=false},label={Text("全部")})
                            FilterChip(unread,{unread=true},label={Text("未读")})
                        }
                        LazyColumn(Modifier.weight(1f),state=listState,contentPadding=PaddingValues(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            val people=listOf(Triple("林晓","这个版本，我们一起试试？",2),Triple("产品协作群","陈越：双栏交互已经更新",12),Triple("Android 开发","折叠屏上的双栏阅读",48),Triple("设计读书会","动效与注意力 · 话题有新回复",0),Triple("收藏消息","已保存：设计评审清单",0))
                                .filter{(!unread||it.third>0)&&(it.first.contains(query)||it.second.contains(query))}
                            if(people.isEmpty())item {Text("没有匹配的会话",Modifier.padding(24.dp))}
                            items(people,key={it.first}) { (name,preview,count) ->
                                Surface(shape=RoundedCornerShape(24.dp),color=MaterialTheme.colorScheme.surfaceContainerLow,modifier=Modifier.fillMaxWidth().then(if(name=="林晓")Modifier.clickable{chat=true} else Modifier)) {
                                    Row(Modifier.padding(16.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                        Surface(shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.secondaryContainer) {Box(Modifier.size(52.dp),contentAlignment=Alignment.Center){Text(name.take(1),style=MaterialTheme.typography.titleLarge)}}
                                        Column(Modifier.weight(1f)){Text(name,fontWeight=FontWeight.SemiBold);Text(preview,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)}
                                        Column(horizontalAlignment=Alignment.End){Text("09:38",style=MaterialTheme.typography.labelSmall);if(count>0)Badge{Text("$count")}}
                                    }
                                }
                            }
                            item {Text("本轮仅林晓会话可进入",Modifier.padding(16.dp),style=MaterialTheme.typography.labelMedium)}
                        }
                    } else {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=chatState,contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            item {Text("今天",Modifier.fillMaxWidth(),style=MaterialTheme.typography.labelMedium)}
                            item { Bubble("把常用操作放近一点，交流会不会更轻松？",false) }
                            item { Bubble("我想先试试聊天与输入。",true) }
                            item { Bubble("这个版本，我们一起试试？",false) }
                            item {TextButton(onClick={reply=true;prefs.edit().putBoolean("reply",true).apply()}){Text("回复这条消息")}}
                            items(sent.size,key={"sent$it"}){i->Bubble(sent[i],true)}
                        }
                        if(reply) Surface(color=MaterialTheme.colorScheme.secondaryContainer,shape=RoundedCornerShape(20.dp),modifier=Modifier.padding(horizontal=12.dp).fillMaxWidth()){
                            Row(Modifier.padding(start=16.dp),verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("回复林晓",style=MaterialTheme.typography.labelMedium);Text("这个版本，我们一起试试？",maxLines=1,overflow=TextOverflow.Ellipsis)};TextButton(onClick={reply=false;prefs.edit().putBoolean("reply",false).apply()}){Text("取消")}}
                        }
                        Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(draft,{saveDraft(it)},Modifier.weight(1f),placeholder={Text("写点什么…")},maxLines=4,shape=RoundedCornerShape(28.dp))
                            FilledTonalButton(onClick={
                                if(draft.isNotBlank()&&sent.size<100){sent=ArrayList(sent).apply{add((if(reply)"回复林晓：\n" else "")+draft.trim())};saveDraft("");reply=false;prefs.edit().putBoolean("reply",false).apply();scope.launch{chatState.animateScrollToItem(3+sent.size)}}
                            },enabled=draft.isNotBlank()&&sent.size<100,modifier=Modifier.heightIn(min=56.dp)){Text("发送")}
                        }
                        if(sent.size>=100)Text("本地样例已达 100 条，请重启样例",Modifier.padding(12.dp))
                    }
                }
            }
        }
    }
    @Composable private fun Bubble(text:String,mine:Boolean) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=if(mine)Arrangement.End else Arrangement.Start) {
            Surface(shape=RoundedCornerShape(topStart=24.dp,topEnd=24.dp,bottomEnd=if(mine)8.dp else 24.dp,bottomStart=if(mine)24.dp else 8.dp),color=if(mine)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,modifier=Modifier.widthIn(max=320.dp)) {
                Column(Modifier.padding(16.dp)){Text(text,style=MaterialTheme.typography.bodyLarge);Text(if(mine)"09:41 · 已发送" else "09:38",Modifier.align(Alignment.End).padding(top=6.dp),style=MaterialTheme.typography.labelSmall)}
            }
        }
    }
}
