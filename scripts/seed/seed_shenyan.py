import sqlite3
from datetime import datetime, timedelta

DB_PATH = r'D:\mobile-agent\mobile-ai-demo-enhanced-fix\data\memory.db'
USER_ID = 'user_沈砚'

now = datetime.now()
records = [
    (
        'agent_summary', 'WEALTH', 'WEALTH_PURCHASE', 'wealth_agent',
        'WEALTH_PURCHASE: 购买华夏现金宝货币基金(001051) 5000.0元 orderId=ORD-huaxia-001 status=ACCEPTED',
        (now - timedelta(days=5)).strftime('%Y-%m-%dT%H:%M:%S.000000'),
        'seed'
    ),
    (
        'agent_summary', 'WEALTH', 'WEALTH_PURCHASE', 'wealth_agent',
        'WEALTH_PURCHASE: 购买汇添富蓝筹稳健混合(519066) 10000.0元 orderId=ORD-huitianfu-002 status=ACCEPTED',
        (now - timedelta(days=2)).strftime('%Y-%m-%dT%H:%M:%S.000000'),
        'seed'
    ),
]

conn = sqlite3.connect(DB_PATH)
c = conn.cursor()

for msg_type, domain, agent, agent_id, content, ts, sid in records:
    c.execute("""
        INSERT INTO memory_message (user_id, session_id, msg_type, domain, agent, agent_id, content, timestamp, extensions)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, '{}')
    """, (USER_ID, sid, msg_type, domain, agent, agent_id, content, ts))

conn.commit()

rows = c.execute("SELECT user_id, domain, substr(content,1,100), timestamp FROM memory_message WHERE user_id=? AND msg_type='agent_summary' ORDER BY timestamp DESC", (USER_ID,)).fetchall()
print(f"agent_summary for {USER_ID}: {len(rows)} records")
for r in rows:
    print(f"  [{r[3]}] {r[1]}: {r[2]}")
conn.close()
