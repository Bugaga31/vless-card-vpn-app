package com.vlesscardvpn.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

/** One accessible target. Its rings are decorative and never simulate progress. */
@Composable
fun ConnectionDial(label:String, on:Boolean, busy:Boolean, healthy:Boolean, modifier:Modifier, onTap:()->Unit) {
    val colors=MaterialTheme.colorScheme
    val accent=when { on && healthy -> Good; on -> colors.secondary; else -> colors.primary }
    val scale=LocalDensity.current.fontScale
    val large=scale>1.3f
    val disk=when { large -> 152.dp; on -> 112.dp; else -> 140.dp }
    val radius=disk+46.dp
    Box(Modifier.fillMaxWidth().height(radius),contentAlignment=Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val r=size.height/2f
            drawCircle(brush=Brush.radialGradient(listOf(accent.copy(alpha=.20f),accent.copy(alpha=.07f),
                Color.Transparent),center=center,radius=1.52f*r),radius=r*1.52f)
            drawCircle(accent.copy(alpha=.17f),r-11.dp.toPx(),style=Stroke(1.dp.toPx()))
            drawCircle(accent.copy(alpha=.12f),r-17.dp.toPx(),style=Stroke(4.dp.toPx()))
            for (i in 0 until 60) {
                val angle=2.0*Math.PI*i/60
                val unit=Offset(cos(angle).toFloat(),sin(angle).toFloat())
                val long=i%5==0
                val from=r-(if(long) 7.dp else 5.dp).toPx()
                drawLine(accent.copy(alpha=if(long) .74f else .30f),center+unit*from,center+unit*(r-1.dp.toPx()),
                    strokeWidth=if(long) 1.8.dp.toPx() else 1.dp.toPx(),cap=StrokeCap.Round)
            }
        }
        val fill=if(on || busy) listOf(colors.surfaceVariant,colors.surface)
            else listOf(colors.primary,colors.primary.copy(alpha=.92f))
        val ink=if(on || busy) accent else colors.onPrimary
        Column(modifier.size(disk).clip(CircleShape).background(Brush.verticalGradient(fill))
            .border(1.dp,if(on || busy) accent.copy(alpha=.75f) else Color.White.copy(alpha=.4f),CircleShape)
            .clickable(role=Role.Button,onClick=onTap),
            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
            if(busy) CircularProgressIndicator(modifier=Modifier.size(42.dp),color=accent,strokeWidth=3.dp)
            else Icon(Icons.Filled.PowerSettingsNew,null,Modifier.size(if(on) 36.dp else 50.dp),tint=ink)
            Spacer(Modifier.height(6.dp))
            if(!large) Text(label,color=ink,fontSize=if(on) 15.sp else 17.sp,fontWeight=FontWeight.Bold,
                maxLines=1,softWrap=false)
            else Text(label,color=ink,fontSize=(21f/scale).sp,fontWeight=FontWeight.Bold,maxLines=1)
        }
    }
}
