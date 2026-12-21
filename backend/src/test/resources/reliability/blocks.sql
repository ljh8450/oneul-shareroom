INSERT INTO synthetic.person
SELECT b*1000+n, CASE WHEN n<=100 THEN 0 WHEN n<=890 THEN 20 WHEN n<=990 THEN 500 ELSE 10000 END,
       CASE WHEN n%10<4 THEN 0 WHEN n%10<9 THEN 1 ELSE 2 END
FROM synthetic.run, generate_series(0,blocks-1) b, generate_series(1,1000) n;

-- 600 positions per block. Owners 1..100 also belong to a second team.
INSERT INTO synthetic.member
SELECT b*150+t, b*1000+1+((row_number() OVER (PARTITION BY b ORDER BY t,pos)-1)%500)::int, pos
FROM synthetic.run, generate_series(0,blocks-1) b, generate_series(1,150) t,
     generate_series(1,CASE WHEN t<=80 THEN 2 WHEN t<=140 THEN 5 WHEN t<=149 THEN 10 ELSE 50 END) pos;
