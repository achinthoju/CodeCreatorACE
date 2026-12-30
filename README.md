# Cod# Y = closing the Hub page stops all tools and the Hub itself
CLOSE_ALL_WITH_HUB=YeCreatorACE




=IFERROR(INDEX($B$1:$B$3000,MATCH(TRIM(CLEAN(SUBSTITUTE(D1,CHAR(160),""))),INDEX(TRIM(CLEAN(SUBSTITUTE($A$1:$A$3000,CHAR(160),""))),0),0)),"NOT FOUND")
