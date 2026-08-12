import sqlite3
conn = sqlite3.connect(r'D:\mobile-agent\mobile-ai-demo-enhanced-fix\data\memory.db')
c = conn.cursor()
rows = c.execute("SELECT user_id, domain, substr(content,1,100), timestamp FROM memory_message WHERE user_id='user_2102' AND msg_type='agent_summary' ORDER BY timestamp DESC").fetchall()
print(f"Total agent_summary for user_2102: {len(rows)}")
for r in rows:
    print(f"  [{r[3]}] {r[1]}: {r[2]}")
conn.close()
