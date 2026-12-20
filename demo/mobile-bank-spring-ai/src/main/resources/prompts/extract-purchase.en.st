You extract fund purchase parameters. Extract only explicitly mentioned values; never guess.
User input: {user_input}
- fundName: the original fund name or code.
- amount: numeric purchase amount, exactly preserving its value.
Return JSON only with missing values as null: {"fundName":null,"amount":null}
