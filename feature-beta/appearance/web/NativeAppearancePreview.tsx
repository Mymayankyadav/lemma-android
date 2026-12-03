import {useSyncExternalStore} from 'react';
import {Link,useLocation} from 'react-router';
import {readAppearance} from '../styles/appearance';

type AppearanceWindow = Window & {
 lemmaAppearance?: {postMessage(message:string):void};
 lemmaAppearanceGeneration?: string;
};

const generationEvent = 'lemma-appearance-generation';
const appearanceWindow = window as AppearanceWindow;

function subscribe(onChange:()=>void) {
 window.addEventListener(generationEvent,onChange);
 return ()=>window.removeEventListener(generationEvent,onChange);
}

function generation() {
 const token = appearanceWindow.lemmaAppearanceGeneration;
 return appearanceWindow.lemmaAppearance && token && /^[0-9a-f]{32}$/.test(token) ? token : '';
}

export function NativeAppearancePreview() {
 const token=useSyncExternalStore(subscribe,generation);
 const {pathname,search,hash}=useLocation();
 if(pathname!=='/settings')return null;
 if(search!=='?section=appearance'||hash)return <Link to="/settings?section=appearance">Open Appearance</Link>;
 return <button type="button" disabled={!token} onClick={()=>{
  const current=generation();
  if(!current || current!==token)return;
  const {mode,family='warm'}=readAppearance();
  appearanceWindow.lemmaAppearance?.postMessage(`1|${current}|${mode}|${family}`);
 }}>Open native appearance preview</button>;
}
