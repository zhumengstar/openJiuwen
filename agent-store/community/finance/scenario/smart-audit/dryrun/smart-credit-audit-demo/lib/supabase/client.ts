import { createClient } from '@supabase/supabase-js';
import type { Database } from '@/types/database.types';
import { localDB } from '@/lib/local-db';

const USE_LOCAL_DB = process.env.NEXT_PUBLIC_USE_LOCAL_DB === 'true';

let supabase: any;

if (USE_LOCAL_DB) {
  // 使用本地JSON数据库
  console.log('✅ Using local JSON database for demo/testing');
  supabase = localDB;
} else {
  // 使用Supabase云数据库
  const supabaseUrl = process.env.NEXT_PUBLIC_SUPABASE_URL!;
  const supabaseAnonKey = process.env.NEXT_PUBLIC_SUPABASE_ANON_KEY!;

  if (!supabaseUrl || !supabaseAnonKey) {
    throw new Error('Missing Supabase environment variables. Set NEXT_PUBLIC_USE_LOCAL_DB=true to use local database.');
  }

  console.log('✅ Using Supabase cloud database');
  supabase = createClient<Database>(supabaseUrl, supabaseAnonKey);
}

export { supabase };
